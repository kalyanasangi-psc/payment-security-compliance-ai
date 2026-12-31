package com.psc.core.evidence;

import static com.psc.core.evidence.LinkedWorld.LOG;
import static com.psc.core.evidence.LinkedWorld.decide;
import static com.psc.core.evidence.LinkedWorld.json;
import static com.psc.core.evidence.LinkedWorld.link;
import static com.psc.core.evidence.LinkedWorld.withdraw;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Linked assessments and evidence offered to another standard (V39, ADR-0035): evidence never
 * counts for a standard before an assessor checked it for that standard. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class SharedEvidenceTest extends IntegrationTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private LinkedWorld w;

  @BeforeEach
  void setUp() throws Exception {
    w = new LinkedWorld(port, artifacts);
  }

  // ---------- Steps ----------

  private JsonNode offered(UUID evidence, int version) {
    JsonNode offer = created(w.offer(w.world.manager, evidence, version));
    OpenApiSchemas.assertValid("SharedEvidence", offer);
    return offer;
  }

  private JsonNode shared(Actor by, String assessment) {
    JsonNode list = ok(by.browser().get("/api/v1/assessments/" + assessment + "/shared-evidence"));
    OpenApiSchemas.assertValid("SharedEvidenceList", list);
    return list.path("items");
  }

  private JsonNode evidenceOf(String assessment, String requirement) {
    JsonNode found =
        ok(
            w.world
                .assessor
                .browser()
                .get(
                    "/api/v1/assessments/"
                        + assessment
                        + "/requirements/"
                        + requirement
                        + "/evidence"));
    OpenApiSchemas.assertValid("RequirementEvidence", found);
    return found.path("items");
  }

  private HttpResponse<String> record(Actor by, UUID evidence, String assessment, LocalDate date) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("evidenceVersion", 1);
    body.put("definitionId", LOG);
    body.put("evidenceDate", date.toString());
    body.put("procedureTypes", List.of("configuration_evidence"));
    body.put("answers", Map.of("retention_days", 400));
    if (assessment != null) {
      body.put("assessmentId", assessment);
    }
    return by.browser().post("/api/v1/evidence/records/" + evidence + "/readings", json(body));
  }

  private String judge(UUID evidence) {
    String at = "/api/v1/assessments/" + w.other + "/requirements/SDS2-LG-1/proposals";
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", "evidenceValidation");
    body.put("proposedValue", "sufficient");
    body.put("rationale", "Checked for this standard.");
    body.put("evidenceIds", List.of(evidence));
    HttpResponse<String> response =
        w.world
            .assessor
            .browser()
            .post(at, json(body), Map.of("If-Match", status("SDS2-LG-1").path("etag").asString()));
    if (response.statusCode() != 200) {
      return code(response);
    }
    JsonNode verdict = Json.read(response.body());
    return "sufficient".equals(verdict.path("resultingValue").asString())
        ? "sufficient"
        : verdict.path("violations").get(0).path("code").asString();
  }

  private void applies() {
    ok(
        w.world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + w.other + "/requirements/SDS2-LG-1/proposals",
                json(
                    Map.of(
                        "dimension",
                        "applicability",
                        "proposedValue",
                        "applicable",
                        "rationale",
                        "Logs are kept.",
                        "evidenceIds",
                        List.of())),
                Map.of("If-Match", status("SDS2-LG-1").path("etag").asString())));
  }

  private JsonNode status(String requirement) {
    return requirement(w.world.manager, w.other, requirement);
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  private static String count(String sql, Object... args) {
    return Fixtures.text("SELECT count(*)::text FROM psc." + sql, args);
  }

  // ---------- Links ----------

  @Test
  void assessmentsOfTwoStandardsAreLinkedAndShownSideBySide() {
    String links = "/api/v1/assessments/" + w.one + "/links";
    JsonNode before = ok(w.world.manager.browser().get(links));
    OpenApiSchemas.assertValid("LinkedAssessments", before);
    assertThat(before.path("items").get(0).path("linked").asBoolean()).isFalse();
    JsonNode after = created(link(w.world.manager, w.one, w.other));
    OpenApiSchemas.assertValid("LinkedAssessments", after);
    assertThat(after.path("items").get(0).path("linked").asBoolean()).isTrue();
    assertThat(after.path("sampleControls").asBoolean()).isTrue();
    assertThat(after.path("items").get(0).path("open").asInt())
        .isEqualTo(after.path("items").get(0).path("total").asInt());
    // From either side, and only once.
    assertThat(code(link(w.world.manager, w.other, w.one))).isEqualTo("ALREADY_LINKED");
    assertThat(w.world.manager.browser().delete(links + "/" + w.other).statusCode()).isEqualTo(204);
    assertThat(w.world.manager.browser().delete(links + "/" + w.other).statusCode()).isEqualTo(404);
  }

  @Test
  void onlyAnotherStandardForTheSameProductAndEnvironmentIsLinked() {
    String same = w.assessment(w.world.environmentId, w.world.packId);
    assertThat(code(link(w.world.manager, w.one, same))).isEqualTo("LINK_NOT_POSSIBLE");
    assertThat(code(link(w.world.manager, w.one, w.one))).isEqualTo("LINK_NOT_POSSIBLE");
    String environment =
        created(
                w.world
                    .admin
                    .browser()
                    .post(
                        "/api/v1/products/" + w.world.productId + "/environments",
                        "{\"name\":\"Test\",\"kind\":\"test\"}"))
            .path("environmentId")
            .asString();
    String elsewhere = w.assessment(environment, w.second.packId());
    assertThat(code(link(w.world.manager, w.one, elsewhere))).isEqualTo("LINK_NOT_POSSIBLE");
    // The database refuses it without Core's check too.
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                w.world.manager.userId(),
                "INSERT INTO psc.assessment_link (tenant_id, first_id, second_id, created_by)"
                    + " VALUES (?, least(?, ?), greatest(?, ?), ?)",
                w.world.tenant.id(),
                UUID.fromString(w.one),
                UUID.fromString(elsewhere),
                UUID.fromString(w.one),
                UUID.fromString(elsewhere),
                w.world.manager.userId()))
        .hasStackTraceContaining("psc:assessment_link_invalid");
  }

  // ---------- Offered evidence ----------

  @Test
  void offeredEvidenceCountsOnlyAfterItWasCheckedForTheOtherStandard() {
    w.linked();
    applies();
    UUID evidence = w.evidence(intake);
    JsonNode offer = offered(evidence, 1);
    assertThat(offer.path("requirementIds").get(0).asString()).isEqualTo("SDS2-LG-1");
    assertThat(offer.path("controls").get(0).asString()).isEqualTo("Regular security routine");
    // Offered only: not evidence there, cannot be answered there, cannot be cited there.
    assertThat(evidenceOf(w.other, "SDS2-LG-1")).isEmpty();
    assertThat(record(w.world.assessor, evidence, w.other, TODAY).statusCode()).isEqualTo(404);
    assertThat(judge(evidence)).isNotEqualTo("sufficient");
    assertThat(code(w.offer(w.world.manager, evidence, 1))).isEqualTo("ALREADY_OFFERED");

    JsonNode toDecide = shared(w.world.assessor, w.other).get(0);
    assertThat(toDecide.path("incoming").asBoolean()).isTrue();
    assertThat(toDecide.path("mayDecide").asBoolean()).isTrue();
    assertThat(shared(w.world.manager, w.other).get(0).path("mayDecide").asBoolean()).isFalse();
    JsonNode accepted = ok(decide(w.world.assessor, toDecide, true, true, null));
    OpenApiSchemas.assertValid("SharedEvidence", accepted);
    assertThat(accepted.path("status").asString()).isEqualTo("accepted");

    JsonNode there = evidenceOf(w.other, "SDS2-LG-1").get(0);
    assertThat(there.path("shared").asBoolean()).isTrue();
    assertThat(there.path("trustLevel").asString()).isEqualTo("T2_manual_upload");
    assertThat(evidenceOf(w.one, "SDS-1.2").get(0).path("shared").asBoolean()).isFalse();
    assertThat(status("SDS2-LG-1").path("evidenceCollection").asString())
        .isEqualTo("partially_collected");
    // Accepted, but this standard's own questions are not answered yet.
    assertThat(judge(evidence)).isNotEqualTo("sufficient");
    created(record(w.world.assessor, evidence, w.other, TODAY));
    assertThat(judge(evidence)).isEqualTo("sufficient");
    // Nothing of it reached the assessment the evidence comes from.
    assertThat(requirement(w.world.manager, w.one, "SDS-1.2").path("evidenceValidation").asString())
        .isEqualTo("not_validated");
    assertThat(evidenceOf(w.one, "SDS-1.2").get(0).path("readings")).isEmpty();
  }

  @Test
  void evidenceTooOldForOneStandardMayStillDoForTheOther() {
    w.linked();
    applies();
    UUID evidence = w.evidence(intake);
    ok(decide(w.world.assessor, offered(evidence, 1), true, true, null));
    // 200 days: within the 365 of the first standard, not within the 90 of the second.
    created(record(w.world.assessor, evidence, w.other, TODAY.minusDays(200)));
    assertThat(judge(evidence)).isNotEqualTo("sufficient");
  }

  @Test
  void refusingNeedsAReasonAndNobodyDecidesAboutTheirOwn() {
    w.linked();
    UUID evidence = w.evidence(intake);
    JsonNode offer = offered(evidence, 1);
    assertThat(code(decide(w.world.assessor, offer, true, false, null)))
        .isEqualTo("CONFIRMATION_MISSING");
    assertThat(code(decide(w.world.assessor, offer, false, false, null)))
        .isEqualTo("REASON_REQUIRED");
    assertThat(code(decide(w.world.assessor, offer, false, true, "It does not fit.")))
        .isEqualTo("REASON_REQUIRED");
    assertThat(code(decide(w.world.assessor, offer, false, false, "Card 4111 1111 1111 1111 seen")))
        .isEqualTo("PROHIBITED_CONTENT");
    JsonNode refused =
        ok(decide(w.world.assessor, offer, false, false, "Older than this standard allows."));
    assertThat(refused.path("status").asString()).isEqualTo("refused");
    assertThat(evidenceOf(w.other, "SDS2-LG-1")).isEmpty();
    assertThat(decide(w.world.assessor2, offer, true, true, null).statusCode()).isEqualTo(412);
    assertThat(code(decide(w.world.assessor2, refused, true, true, null)))
        .isEqualTo("ALREADY_DECIDED");
    // Offered by an assessor: another one decides. The refusal is in the audit trail.
    JsonNode again = created(w.offer(w.world.assessor, evidence, 1));
    HttpResponse<String> own = decide(w.world.assessor, again, true, true, null);
    assertThat(own.statusCode()).isEqualTo(403);
    assertThat(code(own)).isEqualTo("SHARED_EVIDENCE_OWN");
    assertThat(
            count(
                "audit_event WHERE action = 'decideSharedEvidence' AND outcome = 'denied'"
                    + " AND subject_id = ?",
                again.path("sharedEvidenceId").asString()))
        .isEqualTo("1");
    ok(decide(w.world.assessor2, again, true, true, null));
  }

  @Test
  void whoeverContributedTheFileDoesNotAcceptItForAnotherStandard() {
    w.linked();
    Actor both = w.world.actor("internal_assessor");
    UUID evidence =
        EvidenceFlow.readable(
            intake, both, w.world.tenant.id(), w.one, LinkedWorld.CLEANED, "SDS-1.2");
    JsonNode offer = offered(evidence, 1);
    assertThat(shared(both, w.other).get(0).path("mayDecide").asBoolean()).isFalse();
    assertThat(code(decide(both, offer, true, true, null))).isEqualTo("SHARED_EVIDENCE_OWN");
  }

  @Test
  void withdrawnEvidenceNoLongerCounts() {
    w.linked();
    applies();
    UUID evidence = w.evidence(intake);
    JsonNode accepted = ok(decide(w.world.assessor, offered(evidence, 1), true, true, null));
    created(record(w.world.assessor, evidence, w.other, TODAY));
    assertThat(judge(evidence)).isEqualTo("sufficient");
    String card = "4111 1111 " + "1111 1111";
    assertThat(
            code(
                w.world
                    .manager
                    .browser()
                    .post(
                        "/api/v1/shared-evidence/"
                            + accepted.path("sharedEvidenceId").asString()
                            + "/withdrawal",
                        "{\"reason\":\"It shows " + card + "\"}",
                        java.util.Map.of("If-Match", accepted.path("etag").asString()))))
        .isEqualTo("PROHIBITED_CONTENT");
    JsonNode withdrawn = ok(withdraw(w.world.manager, accepted));
    assertThat(withdrawn.path("status").asString()).isEqualTo("withdrawn");
    assertThat(evidenceOf(w.other, "SDS2-LG-1")).isEmpty();
    assertThat(status("SDS2-LG-1").path("evidenceValidation").asString())
        .isEqualTo("not_validated");
    assertThat(judge(evidence)).isNotEqualTo("sufficient");
    // It stays evidence of its own assessment.
    assertThat(evidenceOf(w.one, "SDS-1.2")).hasSize(1);
    assertThat(code(withdraw(w.world.manager, withdrawn))).isEqualTo("ALREADY_DECIDED");
  }

  @Test
  void withoutALinkOrACommonControlNothingIsOffered() throws Exception {
    UUID evidence = w.evidence(intake);
    assertThat(code(w.offer(w.world.manager, evidence, 1))).isEqualTo("NO_COMMON_CONTROL");
    w.linked();
    JsonNode offer = offered(evidence, 1);
    ok(
        w.world
                    .manager
                    .browser()
                    .delete("/api/v1/assessments/" + w.one + "/links/" + w.other)
                    .statusCode()
                == 204
            ? w.world.manager.browser().get("/api/v1/assessments/" + w.one + "/links")
            : null);
    assertThat(code(decide(w.world.assessor, offer, true, true, null)))
        .isEqualTo("EVIDENCE_SUPERSEDED");
    w.linked();
    // A library in which the two standards have nothing in common.
    w.install(library -> {
      ((ArrayNode) library.at("/controls/0/mappings"))
          .forEach(m -> {
            if (m.path("packId").asString().equals(w.second.packId())) {
              ((tools.jackson.databind.node.ObjectNode) m).put("requirementId", "SDS2-AC-1");
            }
          });
      return library;
    });
    // An offer from before does not count on the earlier library, but keeps its words.
    assertThat(code(decide(w.world.assessor, offer, true, true, null)))
        .isEqualTo("NO_COMMON_CONTROL");
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                w.world.assessor.userId(),
                "UPDATE psc.evidence_share SET status = 'accepted', scope_fits = true,"
                    + " age_fits = true, method_fits = true, coverage_fits = true,"
                    + " decided_by = ?, decided_at = now(), row_version = 2 WHERE evidence_id = ?",
                w.world.assessor.userId(),
                evidence))
        .hasStackTraceContaining("psc:evidence_share_no_control");
    assertThat(shared(w.world.assessor, w.other).get(0).path("controls").get(0).asString())
        .isEqualTo("Regular security routine");
    ok(withdraw(w.world.manager, offer));
    assertThat(code(w.offer(w.world.manager, evidence, 1))).isEqualTo("NO_COMMON_CONTROL");
  }

  @Test
  void onlyAnApprovedLibraryThatFitsTheInstalledPacksIsUsed() {
    String used =
        Fixtures.text("SELECT id::text FROM psc.control_library_version WHERE state = 'published'");
    // One approver only; the author approves; the operator approved it.
    refused(library -> {
      ((ArrayNode) library.at("/approval/approvers")).remove(1);
      return library;
    });
    refused(library -> {
      ((ObjectNode) library.at("/approval/approvers/1"))
          .put("principalId", library.at("/approval/authoredBy").asString());
      return library;
    });
    refused(library -> {
      ((ObjectNode) library.at("/approval/approvers/1")).put("principalId", LinkedWorld.OPERATOR);
      return library;
    });
    refused(library -> {
      ((ObjectNode) library.path("approval")).put("status", "draft");
      return library;
    });
    refused(library -> {
      ((ObjectNode) library.at("/controls/0/mappings/0")).put("requirementId", "SDS-9.9");
      return library;
    });
    // An earlier version of the library in use, or the same one again.
    String libraryId =
        Fixtures.text(
            "SELECT library_id FROM psc.control_library_version WHERE id = ?::uuid", used);
    refused(library -> library.put("libraryId", libraryId).put("libraryVersion", "0.9.0"));
    refused(library -> library.put("libraryId", libraryId));
    // Nothing is added to an approved library.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.control_mapping SELECT library_version_id, 'CC-NEW', 'New', pack_id,"
                    + " pack_versions, requirement_id FROM psc.control_mapping"
                    + " WHERE library_version_id = ?::uuid",
                used))
        .hasStackTraceContaining("psc:control_library_invalid");
    assertThat(
            Fixtures.text(
                "SELECT id::text FROM psc.control_library_version WHERE state = 'published'"))
        .isEqualTo(used);
  }

  private void refused(UnaryOperator<ObjectNode> change) {
    assertThatThrownBy(() -> w.install(change))
        .isInstanceOf(com.psc.core.packregistry.internal.OperatorException.class);
  }

  // ---------- Requested once ----------

  @Test
  void oneRequestCoversBothAndTheFileIsOffered() {
    w.linked();
    JsonNode definition = definition(w.world.manager);
    JsonNode also = definition.path("alsoFor").get(0);
    assertThat(also.path("assessmentId").asString()).isEqualTo(w.other);
    assertThat(also.path("definitionId").asString()).isEqualTo(LOG);
    for (Actor by : List.of(w.contributor, w.world.owner)) {
      assertThat(definition(by).path("alsoFor")).isEmpty();
    }
    UUID request =
        UUID.fromString(created(request(w.other, LOG)).path("evidenceRequestId").asString());
    UUID upload = uploadFor(request, null);
    UUID evidence = EvidenceFlow.readable(intake, w.world.tenant.id(), upload, LinkedWorld.CLEANED);
    JsonNode offer = shared(w.world.assessor, w.other).get(0);
    assertThat(offer.path("status").asString()).isEqualTo("offered");
    assertThat(offer.path("evidenceId").asString()).isEqualTo(evidence.toString());
    assertThat(evidenceOf(w.other, "SDS2-LG-1")).isEmpty();
    ok(decide(w.world.assessor, offer, true, true, null));

    // A newer version of the file is offered again, and the old one counts no longer.
    JsonNode replaced = created(EvidenceFlow.replace(w.contributor, w.one, evidence, "SDS-1.2"));
    EvidenceFlow.readable(
        intake,
        w.world.tenant.id(),
        UUID.fromString(replaced.path("uploadId").asString()),
        LinkedWorld.CLEANED);
    JsonNode offers = shared(w.world.assessor, w.other);
    assertThat(offers).hasSize(2);
    assertThat(offers.get(0).path("evidenceVersion").asInt()).isEqualTo(2);
    assertThat(offers.get(0).path("status").asString()).isEqualTo("offered");
    assertThat(offers.get(1).path("current").asBoolean()).isFalse();
    assertThat(evidenceOf(w.other, "SDS2-LG-1")).isEmpty();
  }

  @Test
  void aRequestNamesOnlyDefinitionsWithACommonControl() {
    assertThat(code(request(w.other, LOG))).isEqualTo("NO_COMMON_CONTROL");
    w.linked();
    assertThat(code(request(w.other, "SDS2-EV-ACCESS"))).isEqualTo("NO_COMMON_CONTROL");
    assertThat(code(request(UUID.randomUUID().toString(), LOG))).isEqualTo("NO_COMMON_CONTROL");
    assertThat(count("evidence_request WHERE tenant_id = ?", w.world.tenant.id())).isEqualTo("0");
  }

  private JsonNode definition(Actor by) {
    JsonNode found = null;
    for (JsonNode d :
        ok(by.browser().get("/api/v1/assessments/" + w.one + "/evidence-definitions"))
            .path("items")) {
      if (d.path("definitionId").asString().equals(LinkedWorld.KEYREV)) {
        found = d;
      }
    }
    OpenApiSchemas.assertValid("EvidenceDefinition", found);
    return found;
  }

  private HttpResponse<String> request(String assessment, String definitionId) {
    return w.world
        .manager
        .browser()
        .post(
            "/api/v1/assessments/" + w.one + "/evidence-requests",
            json(
                Map.of(
                    "definitionId",
                    LinkedWorld.KEYREV,
                    "ownerUserId",
                    w.contributor.userId(),
                    "dueDate",
                    TODAY.plusDays(7).toString(),
                    "alsoFor",
                    List.of(Map.of("assessmentId", assessment, "definitionId", definitionId)))));
  }

  private UUID uploadFor(UUID request, String sha256) {
    return UUID.fromString(
        created(announce(w.contributor, w.one, "SDS-1.2", request, sha256, false))
            .path("uploadId")
            .asString());
  }

  private static HttpResponse<String> announce(
      Actor by,
      String assessment,
      String requirement,
      UUID request,
      String sha256,
      boolean despite) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("assessmentId", assessment);
    body.put("requirementIds", List.of(requirement));
    body.put("fileName", "routine.csv");
    body.put("contentType", "text/csv");
    body.put("sizeBytes", EvidenceFlow.SIZE);
    if (request != null) {
      body.put("evidenceRequestId", request);
    }
    if (sha256 != null) {
      body.put("sha256", sha256);
      body.put("despiteKnownFile", despite);
    }
    return by.browser().post("/api/v1/evidence/uploads", json(body));
  }

  // ---------- The same file twice ----------

  @Test
  void theSameFileIsRecognisedWithinTheProduct() {
    w.linked();
    UUID evidence = w.evidence(intake);
    String hash =
        Fixtures.text(
            "SELECT u.received_sha256 FROM psc.evidence_upload u JOIN psc.evidence_version v"
                + " ON v.upload_id = u.id WHERE v.evidence_id = ?",
            evidence);
    HttpResponse<String> again = announce(w.world.manager, w.other, "SDS2-LG-1", null, hash, false);
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(code(again)).isEqualTo("EVIDENCE_KNOWN");
    assertThat(Json.read(again.body()).path("evidenceId").asString())
        .isEqualTo(evidence.toString());
    // Somebody who only contributes hears of their own files alone.
    Actor another = w.world.actor("evidence_contributor");
    created(announce(another, w.other, "SDS2-LG-1", null, hash, false));
    created(announce(w.world.manager, w.other, "SDS2-LG-1", null, hash, true));
    created(announce(w.world.manager, w.other, "SDS2-LG-1", null, EvidenceFlow.sha256("x"), false));
  }

  // ---------- Who may ----------

  @Test
  void rolesAndOtherCompaniesAreKeptOut() throws Exception {
    w.linked();
    UUID evidence = w.evidence(intake);
    JsonNode offer = offered(evidence, 1);
    for (Actor by : List.of(w.world.manager, w.world.admin, w.world.owner, w.contributor)) {
      assertThat(decide(by, offer, true, true, null).statusCode()).isEqualTo(403);
    }
    for (Actor by : List.of(w.world.owner, w.contributor, w.world.actor("external_assessor"))) {
      assertThat(link(by, w.one, w.other).statusCode()).isEqualTo(403);
    }
    for (Actor by :
        List.of(w.world.admin, w.world.owner, w.contributor, w.world.actor("external_assessor"))) {
      assertThat(w.offer(by, evidence, 1).statusCode()).isEqualTo(403);
      assertThat(withdraw(by, offer).statusCode()).isEqualTo(403);
    }
    LinkedWorld stranger = new LinkedWorld(port, artifacts);
    Actor elsewhere = w.world.actor("internal_assessor", "compliance_manager");
    Fixtures.exec(
        "UPDATE psc.membership SET scope = ?::jsonb WHERE user_id = ?",
        "{\"type\":\"products\",\"productIds\":[\"" + UUID.randomUUID() + "\"]}",
        elsewhere.userId());
    for (Actor by : List.of(stranger.world.assessor, elsewhere)) {
      assertThat(decide(by, offer, true, true, null).statusCode()).isEqualTo(404);
      for (String path : List.of("/links", "/shared-evidence")) {
        assertThat(by.browser().get("/api/v1/assessments/" + w.other + path).statusCode())
            .isEqualTo(404);
      }
    }
    for (Actor by : List.of(stranger.world.manager, elsewhere)) {
      assertThat(w.offer(by, evidence, 1).statusCode()).isEqualTo(404);
      assertThat(withdraw(by, offer).statusCode()).isEqualTo(404);
      assertThat(link(by, w.one, w.other).statusCode()).isEqualTo(404);
    }
    assertThat(link(w.world.manager, w.one, stranger.other).statusCode()).isEqualTo(404);
  }

  @Test
  void theDatabaseTakesNoMappingWithoutAnAcceptedOffer() {
    w.linked();
    UUID evidence = w.evidence(intake);
    offered(evidence, 1);
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.evidence_mapping (id, tenant_id, evidence_version_id, version_id,"
                    + " requirement_id) SELECT gen_random_uuid(), s.tenant_id,"
                    + " s.evidence_version_id, s.version_id, 'SDS2-LG-1' FROM psc.evidence_share s"
                    + " WHERE s.evidence_id = ?",
                evidence))
        .hasStackTraceContaining("psc:evidence_upload_mismatch");
    // Nor from whoever contributed the file.
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                w.contributor.userId(),
                "UPDATE psc.evidence_share SET status = 'accepted', scope_fits = true,"
                    + " age_fits = true, method_fits = true, coverage_fits = true,"
                    + " decided_by = ?, decided_at = now(), row_version = 2 WHERE evidence_id = ?",
                w.contributor.userId(),
                evidence))
        .hasStackTraceContaining("psc:evidence_share_own");
    // Nor an offer that was accepted from the start, or by the person who made it.
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                w.world.manager.userId(),
                "UPDATE psc.evidence_share SET status = 'accepted', scope_fits = true,"
                    + " age_fits = true, method_fits = true, coverage_fits = true,"
                    + " decided_by = offered_by, decided_at = now(), row_version = 2"
                    + " WHERE evidence_id = ?",
                evidence))
        .hasStackTraceContaining("evidence_share_check");
  }
}
