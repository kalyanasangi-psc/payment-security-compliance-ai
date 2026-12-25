package com.psc.core.evidence;

import static com.psc.core.evidence.EvidenceFlow.SIZE;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Upload API (createUpload, getUploadStatus, getEvidenceRecord), the intake to accepted evidence,
 * and the transition guards that now see that evidence (G08, G02, G15). Synthetic data only.
 */
class EvidenceUploadTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
  }

  private static JsonNode problem(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid("Problem", body);
    return body;
  }

  @Test
  void createUploadPinsTheVersionAndReturnsAPresignedPost() {
    Actor contributor = world.actor("evidence_contributor");
    String body = EvidenceFlow.body(assessmentId, List.of("SDS-1.1", "SDS-1.2"), SIZE);
    UUID key = UUID.randomUUID();
    HttpResponse<String> created =
        contributor.browser().post("/api/v1/evidence/uploads", body, key, true);
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    JsonNode presigned = Json.read(created.body());
    OpenApiSchemas.assertValidResponse("createUpload", "201", presigned);
    String uploadId = presigned.path("uploadId").asString();
    String objectKey = world.tenant.id() + "/" + uploadId + "/";
    assertThat(presigned.path("fields").path("key").asString()).startsWith(objectKey);

    // Pinned server-side: tenant from the session, the assessment's current version.
    assertThat(
            Fixtures.text(
                "SELECT u.tenant_id::text || '|' || (u.version_id = v.id)::text || '|' || u.stage"
                    + " || '|' || u.uploaded_by::text FROM psc.evidence_upload u"
                    + " JOIN psc.assessment_version v ON v.assessment_id = u.assessment_id"
                    + " WHERE u.id = ?::uuid",
                uploadId))
        .isEqualTo(world.tenant.id() + "|true|created|" + contributor.userId());

    // Idempotent replay: the same upload with a freshly presigned POST, one row.
    HttpResponse<String> replay =
        contributor.browser().post("/api/v1/evidence/uploads", body, key, true);
    assertThat(replay.statusCode()).isEqualTo(201);
    JsonNode replayed = Json.read(replay.body());
    OpenApiSchemas.assertValidResponse("createUpload", "201", replayed);
    assertThat(replayed.path("uploadId").asString()).isEqualTo(uploadId);
    assertThat(replayed.path("fields").path("key").asString())
        .isEqualTo(presigned.path("fields").path("key").asString());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_upload WHERE assessment_id = ?::uuid",
                assessmentId))
        .isEqualTo(1);
    // The idempotency record keeps only the upload id, never the presigned form (review M4).
    assertThat(
            Fixtures.text(
                "SELECT string_agg(k, ',') FROM psc.idempotency_key i,"
                    + " jsonb_object_keys(i.response_body) k"
                    + " WHERE i.route = 'createUpload' AND i.idem_key = ?",
                key))
        .isEqualTo("uploadId");

    JsonNode status = EvidenceFlow.status(contributor, UUID.fromString(uploadId));
    OpenApiSchemas.assertValidResponse("getUploadStatus", "200", status);
    assertThat(status.path("stage").asString()).isEqualTo("awaiting_upload");

    // Once the file has arrived, a replay is a conflict, not a second upload slot.
    intake.received(UUID.fromString(uploadId), EvidenceFlow.sha256("synthetic-r"), SIZE);
    HttpResponse<String> late =
        contributor.browser().post("/api/v1/evidence/uploads", body, key, true);
    assertThat(problem(late, 409).path("code").asString()).isEqualTo("UPLOAD_NOT_AWAITING");
  }

  @Test
  void createUploadRefusesOutOfScopeClosedUnknownOversizedAndEvidenceRequests() {
    Actor m = world.manager;
    // Another tenant: 404, never 403.
    Actor stranger =
        new Actor(Users.signIn(port, Fixtures.tenant("evx"), "org_admin").browser(), null, null);
    assertThat(
            problem(EvidenceFlow.create(stranger, assessmentId, "SDS-1.1"), 404)
                .path("code")
                .asString())
        .isEqualTo("NOT_FOUND");
    // Same tenant, membership limited to another product: 404.
    Actor scoped = world.actor("evidence_contributor");
    Fixtures.scopeToProducts(scoped.userId(), UUID.randomUUID().toString());
    problem(EvidenceFlow.create(scoped, assessmentId, "SDS-1.1"), 404);
    // Unknown requirement: 422.
    assertThat(
            problem(EvidenceFlow.create(m, assessmentId, "SDS-1.1", "SDS-9.9"), 422)
                .path("code")
                .asString())
        .isEqualTo("UNKNOWN_REQUIREMENT");
    // Above 200 MiB: 400.
    HttpResponse<String> big =
        m.browser()
            .post(
                "/api/v1/evidence/uploads",
                EvidenceFlow.body(assessmentId, List.of("SDS-1.1"), 209_715_201L));
    problem(big, 400);
    // Evidence requests do not exist yet: 422.
    String withRequest =
        EvidenceFlow.body(assessmentId, List.of("SDS-1.1"), SIZE)
            .replaceFirst("\\}$", ",\"evidenceRequestId\":\"" + UUID.randomUUID() + "\"}");
    assertThat(
            problem(m.browser().post("/api/v1/evidence/uploads", withRequest), 422)
                .path("code")
                .asString())
        .isEqualTo("EVIDENCE_REQUESTS_NOT_AVAILABLE");
    // A tenant value in the body is not accepted (additionalProperties: false).
    String withTenant =
        EvidenceFlow.body(assessmentId, List.of("SDS-1.1"), SIZE)
            .replaceFirst("\\}$", ",\"tenantId\":\"" + UUID.randomUUID() + "\"}");
    problem(m.browser().post("/api/v1/evidence/uploads", withTenant), 400);
    // Closed (cancelled) assessment: 409.
    move(m, assessmentId, "discovery", "profile_confirmation", "cancelled");
    assertThat(
            problem(EvidenceFlow.create(m, assessmentId, "SDS-1.1"), 409).path("code").asString())
        .isEqualTo("VERSION_IMMUTABLE");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_upload WHERE assessment_id = ?::uuid",
                assessmentId))
        .isZero();
  }

  @Test
  void onlyContributingRolesCreateUploadsAndEveryTenantRoleReadsStatus() {
    Set<String> allowed =
        Set.of(
            "org_admin",
            "compliance_manager",
            "security_manager",
            "product_owner",
            "evidence_contributor",
            "internal_assessor");
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    List<String> mismatches = new ArrayList<>();
    for (String role :
        List.of(
            "org_admin",
            "compliance_manager",
            "security_manager",
            "product_owner",
            "evidence_contributor",
            "security_tester",
            "internal_assessor",
            "external_assessor",
            "lab_reviewer",
            "readonly_auditor")) {
      Actor actor = world.actor(role);
      int create = EvidenceFlow.create(actor, assessmentId, "SDS-1.1").statusCode();
      if (create != (allowed.contains(role) ? 201 : 403)) {
        mismatches.add(role + " createUpload -> " + create);
      }
      int read = actor.browser().get("/api/v1/evidence/uploads/" + uploadId).statusCode();
      if (read != 200) {
        mismatches.add(role + " getUploadStatus -> " + read);
      }
    }
    assertThat(mismatches).isEmpty();
  }

  @Test
  void acceptedEvidenceIsRecordedMappedAndMovesEvidenceCollection() {
    Actor uploader = world.owner;
    UUID uploadId = EvidenceFlow.upload(uploader, assessmentId, "SDS-1.1");
    UUID tenant = world.tenant.id();

    String hash = EvidenceFlow.sha256("synthetic-original-" + uploadId);
    assertThat(intake.received(uploadId, hash, SIZE).changed()).isTrue();
    assertThat(EvidenceFlow.status(uploader, uploadId).path("stage").asString())
        .isEqualTo("scanning");
    intake.scanned(uploadId, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
    assertThat(EvidenceFlow.status(uploader, uploadId).path("stage").asString())
        .isEqualTo("parsing");
    intake.parsed(uploadId, "parser-1.0.0", EvidenceFlow.intermediate(uploadId), hash);
    assertThat(EvidenceFlow.status(uploader, uploadId).path("stage").asString()).isEqualTo("dlp");
    assertThat(requirement(uploader, assessmentId, "SDS-1.1").path("evidenceCollection").asString())
        .isEqualTo("not_requested");

    EvidenceIntake.Result result =
        intake.accepted(uploadId, EvidenceFlow.cleaned(tenant, uploadId));
    assertThat(result.changed()).isTrue();
    UUID evidenceId = result.evidenceId();

    JsonNode status = EvidenceFlow.status(uploader, uploadId);
    OpenApiSchemas.assertValidResponse("getUploadStatus", "200", status);
    assertThat(status.path("stage").asString()).isEqualTo("accepted");
    assertThat(status.path("evidenceId").asString()).isEqualTo(evidenceId.toString());

    // Core-sourced transition through the transition service (G14), with history.
    assertThat(requirement(uploader, assessmentId, "SDS-1.1").path("evidenceCollection").asString())
        .isEqualTo("partially_collected");
    assertThat(requirement(uploader, assessmentId, "SDS-1.2").path("evidenceCollection").asString())
        .isEqualTo("not_requested");
    assertThat(
            Fixtures.text(
                "SELECT h.source || '|' || h.to_value FROM psc.requirement_status_history h"
                    + " JOIN psc.assessment_version v ON v.id = h.version_id"
                    + " WHERE v.assessment_id = ?::uuid AND h.dimension = 'evidence_collection'",
                assessmentId))
        .isEqualTo("core|partially_collected");

    JsonNode record = ok(world.manager.browser().get("/api/v1/evidence/records/" + evidenceId));
    OpenApiSchemas.assertValidResponse("getEvidenceRecord", "200", record);
    assertThat(record.path("tenantId").asString()).isEqualTo(tenant.toString());
    assertThat(record.path("trustLevel").asString()).isEqualTo("T2_manual_upload");
    assertThat(record.path("collectionMethod").asString()).isEqualTo("manual_upload");
    assertThat(record.path("collector").path("principalId").asString())
        .isEqualTo(uploader.userId().toString());
    assertThat(record.path("pipeline").path("uploadId").asString()).isEqualTo(uploadId.toString());
    assertThat(record.path("pipeline").path("scannerVersion").asString())
        .isEqualTo("scanner-1.0.0");
    assertThat(record.path("mappings").path("requirements").get(0).path("requirementId").asString())
        .isEqualTo("SDS-1.1");
    assertThat(record.path("mappings").path("requirements").get(0).path("packId").asString())
        .isEqualTo(world.packId);
    assertThat(record.has("objectKey")).isFalse();

    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE event_type = 'evidence.updated'"
                    + " AND subject_id = ?",
                evidenceId.toString()))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND outcome = 'success'"
                    + " AND subject_id = ? AND action IN ('createUpload', 'evidenceUploadReceived',"
                    + " 'evidenceUploadScanned', 'evidenceUploadParsed', 'evidenceAccepted')",
                tenant,
                uploadId.toString()))
        .isEqualTo(5);
    // Pipeline steps carry no user: the system binding has none.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action = 'evidenceAccepted' AND actor_user_id IS NULL",
                uploadId.toString()))
        .isEqualTo(1);

    // Another product scope sees nothing: 404.
    Actor scoped = world.actor("compliance_manager");
    Fixtures.scopeToProducts(scoped.userId(), UUID.randomUUID().toString());
    problem(scoped.browser().get("/api/v1/evidence/records/" + evidenceId), 404);
    problem(scoped.browser().get("/api/v1/evidence/uploads/" + uploadId), 404);
    problem(world.manager.browser().get("/api/v1/evidence/records/" + UUID.randomUUID()), 404);
  }

  @Test
  void stageTransitionsAreOneTimeAndRefusalsAreAudited() {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String hash = EvidenceFlow.sha256("synthetic-original-" + uploadId);

    // Out of order: parsed before scanned.
    assertRefused(
        () -> intake.parsed(uploadId, "parser-1.0.0", EvidenceFlow.intermediate(uploadId), hash),
        "STAGE_ORDER");
    assertThat(intake.received(uploadId, hash, SIZE).changed()).isTrue();
    // Same outcome replayed: no-op. A conflicting hash: refused.
    assertThat(intake.received(uploadId, hash, SIZE).changed()).isFalse();
    assertRefused(
        () -> intake.received(uploadId, EvidenceFlow.sha256("other"), SIZE), "CONFLICTING_OUTCOME");
    intake.scanned(uploadId, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
    // A conflicting verdict after a clean scan.
    assertRefused(
        () ->
            intake.scanned(
                uploadId, "scanner-1.0.0", EvidenceIntake.Verdict.REJECTED, "malware_detected"),
        "CONFLICTING_OUTCOME");
    assertThat(
            intake.scanned(uploadId, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null).changed())
        .isFalse();
    intake.parsed(uploadId, "parser-1.0.0", EvidenceFlow.intermediate(uploadId), hash);
    UUID evidenceId =
        intake.accepted(uploadId, EvidenceFlow.cleaned(tenant, uploadId)).evidenceId();
    // Accepted again with the same content: no-op with the same record.
    EvidenceIntake.Result again = intake.accepted(uploadId, EvidenceFlow.cleaned(tenant, uploadId));
    assertThat(again.changed()).isFalse();
    assertThat(again.evidenceId()).isEqualTo(evidenceId);
    // Accepted again with a different report: refused (review L3).
    EvidenceIntake.Cleaned original = EvidenceFlow.cleaned(tenant, uploadId);
    assertRefused(
        () ->
            intake.accepted(
                uploadId,
                new EvidenceIntake.Cleaned(
                    original.objectKey(),
                    original.integritySha256(),
                    "restricted",
                    original.dlpOutcome(),
                    original.rulesetVersion(),
                    original.redactionCount(),
                    original.categories(),
                    original.transformations(),
                    original.originalSha256(),
                    original.inputSha256())),
        "CONFLICTING_OUTCOME");
    // Same key and hash but different transformations: refused (re-review item 5).
    assertRefused(
        () ->
            intake.accepted(
                uploadId,
                new EvidenceIntake.Cleaned(
                    original.objectKey(),
                    original.integritySha256(),
                    original.classification(),
                    original.dlpOutcome(),
                    original.rulesetVersion(),
                    original.redactionCount(),
                    original.categories(),
                    List.of(
                        new EvidenceIntake.Transformation(
                            "parse", "parser", "9.9.9", java.time.Instant.EPOCH)),
                    original.originalSha256(),
                    original.inputSha256())),
        "CONFLICTING_OUTCOME");
    // After terminal: refused.
    assertRefused(
        () -> intake.failed(uploadId, EvidenceIntake.RejectionStage.PARSE, "parser_crashed", false),
        "UPLOAD_TERMINAL");
    assertRefused(
        () ->
            intake.rejected(
                uploadId, EvidenceIntake.RejectionStage.DLP, "prohibited_content", null),
        "UPLOAD_TERMINAL");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", uploadId))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND subject_id = ?"
                    + " AND outcome = 'denied' AND details ->> 'source' = 'pipeline'",
                tenant,
                uploadId.toString()))
        .isEqualTo(7);
    assertThat(
            Fixtures.text(
                "SELECT details ->> 'reason' FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action = 'evidenceUploadParsed' AND outcome = 'denied'",
                uploadId.toString()))
        .isEqualTo("STAGE_ORDER");
  }

  @Test
  void rejectedContentKeepsOnlyHashSizeTypeAndReason() {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String hash = EvidenceFlow.toParsed(intake, uploadId);
    EvidenceIntake.Result result =
        intake.rejected(uploadId, EvidenceIntake.RejectionStage.DLP, "prohibited_content", null);
    assertThat(result.stage()).isEqualTo("rejected");
    assertThat(
            Fixtures.text(
                "SELECT coalesce(file_name, '-') || '|' || original_sha256 || '|' || size_bytes"
                    + " || '|' || content_type || '|' || rejection_stage || '|' || rejection_reason"
                    + " FROM psc.evidence_upload WHERE id = ?",
                uploadId))
        .isEqualTo("-|" + hash + "|" + SIZE + "|application/pdf|dlp|prohibited_content");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", uploadId))
        .isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_record WHERE assessment_id = ?::uuid",
                assessmentId))
        .isZero();
    JsonNode status = EvidenceFlow.status(world.manager, uploadId);
    OpenApiSchemas.assertValidResponse("getUploadStatus", "200", status);
    assertThat(status.path("stage").asString()).isEqualTo("rejected");
    assertThat(status.path("rejectionReason").asString()).isEqualTo("prohibited_content");
    assertThat(
            requirement(world.manager, assessmentId, "SDS-1.1")
                .path("evidenceCollection")
                .asString())
        .isEqualTo("not_requested");

    // A malware verdict rejects at the scan stage.
    UUID infected = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    intake.received(infected, EvidenceFlow.sha256("synthetic-infected"), SIZE);
    intake.scanned(infected, "scanner-1.0.0", EvidenceIntake.Verdict.REJECTED, "malware_detected");
    assertThat(
            Fixtures.text(
                "SELECT stage || '|' || rejection_stage FROM psc.evidence_upload WHERE id = ?",
                infected))
        .isEqualTo("rejected|scan");
  }

  @Test
  void acceptedRefusesAForeignRuleSetARejectedOutcomeAndAForeignKey() {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, uploadId);
    assertRefused(
        () ->
            intake.accepted(
                uploadId,
                EvidenceFlow.cleaned(tenant, uploadId, EvidenceIntake.DlpOutcome.CLEAN, "0.0.1")),
        "DLP_RULESET_MISMATCH");
    assertRefused(
        () ->
            intake.accepted(
                uploadId,
                EvidenceFlow.cleaned(
                    tenant,
                    uploadId,
                    EvidenceIntake.DlpOutcome.REJECTED,
                    com.psc.core.shared.dlp.DlpRuleset.packaged().version())),
        "DLP_OUTCOME_REJECTED");
    assertRefused(
        () -> intake.accepted(uploadId, EvidenceFlow.cleaned(UUID.randomUUID(), uploadId)),
        "INVALID_OBJECT_KEY");
    // The cleaned object is never the quarantine object (review L4).
    String quarantine =
        Fixtures.text("SELECT object_key FROM psc.evidence_upload WHERE id = ?", uploadId);
    EvidenceIntake.Cleaned valid = EvidenceFlow.cleaned(tenant, uploadId);
    assertRefused(
        () ->
            intake.accepted(
                uploadId,
                new EvidenceIntake.Cleaned(
                    quarantine,
                    valid.integritySha256(),
                    valid.classification(),
                    valid.dlpOutcome(),
                    valid.rulesetVersion(),
                    valid.redactionCount(),
                    valid.categories(),
                    valid.transformations(),
                    valid.originalSha256(),
                    valid.inputSha256())),
        "INVALID_OBJECT_KEY");
    assertThat(Fixtures.text("SELECT stage FROM psc.evidence_upload WHERE id = ?", uploadId))
        .isEqualTo("parsed");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", uploadId))
        .isZero();
  }

  @Test
  void theTenantComesOnlyFromTheUploadRow() {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    Fixtures.Tenant other = Fixtures.tenant("evo");
    // A caller bound to another tenant still works on the upload's own tenant.
    EvidenceIntake.Result result =
        com.psc.core.shared.security.TenantContextHolder.callInTenant(
            other.id(), () -> intake.received(uploadId, EvidenceFlow.sha256("synthetic-x"), SIZE));
    assertThat(result.stage()).isEqualTo("received");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND tenant_id = ?",
                uploadId.toString(),
                world.tenant.id()))
        .isGreaterThanOrEqualTo(2);
    assertThat(
            Fixtures.count("SELECT count(*) FROM psc.audit_event WHERE tenant_id = ?", other.id()))
        .isZero();
    // An unknown upload is refused and recorded as a platform event.
    UUID unknown = UUID.randomUUID();
    assertRefused(
        () -> intake.failed(unknown, EvidenceIntake.RejectionStage.PARSE, "parser_crashed", false),
        "UNKNOWN_UPLOAD");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'evidenceUploadFailed'"
                    + " AND details ->> 'uploadId' = ?",
                unknown.toString()))
        .isEqualTo(1);
    // A tenant that is not active has no intake: refused like an unknown upload (review L2).
    Fixtures.suspend(world.tenant);
    assertRefused(
        () -> intake.failed(uploadId, EvidenceIntake.RejectionStage.PARSE, "parser_crashed", false),
        "UNKNOWN_UPLOAD");
    assertThat(Fixtures.text("SELECT stage FROM psc.evidence_upload WHERE id = ?", uploadId))
        .isEqualTo("received");
  }

  @Test
  void guardsSeeAcceptedEvidence() throws Exception {
    Actor m = world.manager;
    Actor uploader = world.assessor2;
    ok(propose(m, assessmentId, "SDS-1.1", "applicability", "applicable", "Stores the data"));
    UUID uploadId = EvidenceFlow.upload(uploader, assessmentId, "SDS-1.1");
    UUID evidenceId = EvidenceFlow.accept(intake, world.tenant.id(), uploadId);

    // G02: Satisfied still downgrades: no facts are extracted from uploads until 1.6 (M2).
    JsonNode satisfied =
        ok(cite(world.assessor, "SDS-1.1", "satisfied", "Fine", List.of(evidenceId)));
    assertThat(satisfied.path("verdict").asString()).isEqualTo("downgraded");
    assertThat(satisfied.path("resultingValue").asString()).isEqualTo("insufficient_evidence");
    assertThat(
            satisfied.path("violations").valueStream().map(v -> v.path("code").asString()).toList())
        .contains("GUARDRAIL_G2_NO_EVIDENCE_FACTS");

    // G08 with M3: the cited evidence must be this requirement's. Fabricated, other-requirement
    // and other-tenant ids are refused.
    UUID otherRequirement = EvidenceFlow.upload(uploader, assessmentId, "SDS-1.2");
    UUID otherRequirementEvidence =
        EvidenceFlow.accept(intake, world.tenant.id(), otherRequirement);
    AssessmentWorld foreign = new AssessmentWorld(port, artifacts.resolve("foreign"), "sds-1");
    String foreignAssessment = foreign.createAssessment(foreign.manager);
    UUID foreignEvidence =
        EvidenceFlow.accept(
            intake,
            foreign.tenant.id(),
            EvidenceFlow.upload(foreign.manager, foreignAssessment, "SDS-1.1"));
    for (UUID cited : List.of(UUID.randomUUID(), otherRequirementEvidence, foreignEvidence)) {
      JsonNode refused =
          problem(
              cite(world.assessor, "SDS-1.1", "not_satisfied", "Open rule", List.of(cited)), 422);
      assertThat(refused.path("code").asString()).isEqualTo("GUARDRAIL_G8_EVIDENCE_NOT_CITED");
    }
    assertThat(
            problem(cite(world.assessor, "SDS-1.1", "not_satisfied", "Open rule", List.of()), 422)
                .path("code")
                .asString())
        .isEqualTo("GUARDRAIL_G8_EVIDENCE_NOT_CITED");

    // G08: Not Satisfied is allowed with cited evidence of the failure.
    JsonNode failed =
        ok(
            cite(
                world.assessor,
                "SDS-1.1",
                "not_satisfied",
                "The uploaded review shows an open rule",
                List.of(evidenceId)));
    assertThat(failed.path("verdict").asString()).isEqualTo("allowed");

    // G15: the uploader may not accept the conclusion; another reviewer may.
    String etag = requirement(m, assessmentId, "SDS-1.1").path("etag").asString();
    String acceptBody = "{\"decision\":\"accept\"}";
    HttpResponse<String> self = accept(uploader, etag, acceptBody);
    assertThat(problem(self, 403).path("code").asString())
        .isEqualTo("GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR");
    HttpResponse<String> other = accept(world.manager2, etag, acceptBody);
    assertThat(other.statusCode()).as(other.body()).isEqualTo(200);
  }

  /** A finding proposal citing evidence ids. */
  private HttpResponse<String> cite(
      Actor by, String requirementId, String value, String rationale, List<UUID> evidenceIds) {
    Map<String, Object> body = new java.util.LinkedHashMap<>();
    body.put("dimension", "finding");
    body.put("proposedValue", value);
    body.put("rationale", rationale);
    body.put("evidenceIds", evidenceIds.stream().map(UUID::toString).toList());
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/requirements/" + requirementId + "/proposals",
            com.psc.core.support.Passkey.json().writeValueAsString(body),
            Map.of(
                "If-Match", requirement(by, assessmentId, requirementId).path("etag").asString()));
  }

  /** Two identical stage calls at once: one change, one no-op (row lock, one-time stages). */
  @Test
  void parallelIdenticalStageCallsChangeOnce() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String hash = EvidenceFlow.sha256("synthetic-parallel-" + uploadId);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
      List<java.util.concurrent.Future<EvidenceIntake.Result>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(() -> {
              start.await();
              return intake.received(uploadId, hash, SIZE);
            }));
      }
      start.countDown();
      List<Boolean> changed = new ArrayList<>();
      for (java.util.concurrent.Future<EvidenceIntake.Result> call : calls) {
        changed.add(call.get(30, java.util.concurrent.TimeUnit.SECONDS).changed());
      }
      assertThat(changed).containsExactlyInAnyOrder(true, false);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action = 'evidenceUploadReceived' AND outcome = 'success'",
                uploadId.toString()))
        .isEqualTo(1);
  }

  /**
   * Two different uploads for the same requirement accepted at once both succeed: the requirement
   * row lock serialises the Core-sourced write (re-review item 4).
   */
  @Test
  void parallelAcceptancesForOneRequirementBothSucceed() throws Exception {
    UUID tenant = world.tenant.id();
    List<UUID> uploads =
        List.of(
            EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1"),
            EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1"));
    uploads.forEach(u -> EvidenceFlow.toParsed(intake, u));
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
      List<java.util.concurrent.Future<EvidenceIntake.Result>> calls = new ArrayList<>();
      for (UUID upload : uploads) {
        calls.add(
            pool.submit(() -> {
              start.await();
              return intake.accepted(upload, EvidenceFlow.cleaned(tenant, upload));
            }));
      }
      start.countDown();
      for (java.util.concurrent.Future<EvidenceIntake.Result> call : calls) {
        assertThat(call.get(30, java.util.concurrent.TimeUnit.SECONDS).stage())
            .isEqualTo("accepted");
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            requirement(world.manager, assessmentId, "SDS-1.1")
                .path("evidenceCollection")
                .asString())
        .isEqualTo("partially_collected");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status_history h"
                    + " JOIN psc.assessment_version v ON v.id = h.version_id"
                    + " WHERE v.assessment_id = ?::uuid AND h.dimension = 'evidence_collection'",
                assessmentId))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_mapping m JOIN psc.evidence_version v"
                    + " ON v.id = m.evidence_version_id WHERE v.upload_id::text = ANY(?)",
                (Object) uploads.stream().map(UUID::toString).toArray(String[]::new)))
        .isEqualTo(2);
  }

  private HttpResponse<String> accept(Actor by, String etag, String body) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/requirements/SDS-1.1/acceptance",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(),
                        "acceptRequirementConclusion",
                        "requirement_status",
                        assessmentId + ":SDS-1.1",
                        AssessmentWorld.bound(etag, body))));
  }

  private static void assertRefused(Runnable call, String code) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            EvidenceIntake.Refused.class, e -> assertThat(e.code()).isEqualTo(code));
  }
}
