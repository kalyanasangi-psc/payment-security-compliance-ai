package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.bound;
import static com.psc.core.support.AssessmentWorld.decide;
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
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Gaps and the measures that fix them (V28, ADR-0025 amendment 3): who may, which proof counts, and
 * who accepts a fix. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class RemediationTest extends IntegrationTest {

  private static final String REQ = "SDS-1.2"; // T2, document review, 365 days
  private static final String COLUMNS =
      "tenant_id, evidence_version_id, version_id, definition_id, fact_key, requirement_ids,"
          + " answers, procedure_types, evidence_date";
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
  private static final String TEXT =
      "{\"format\":\"csv\",\"units\":[{\"name\":\"r.csv\",\"format\":\"csv\","
          + "\"content\":[[\"key\",\"reviewed\"],[\"demo-1\",\"yes\"]]}]}";

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor contributor;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    contributor = world.actor("evidence_contributor");
  }

  // ---------- Steps ----------

  private UUID evidence(String... requirementIds) {
    return EvidenceFlow.readable(
        intake, contributor, world.tenant.id(), assessmentId, TEXT, requirementIds);
  }

  private static JsonNode read(Actor by, UUID evidence, LocalDate date, boolean performed) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("evidenceVersion", 1);
    body.put("definitionId", "SDS-EV-KEYREV");
    body.put("evidenceDate", date.toString());
    body.put("procedureTypes", List.of("document_review"));
    body.put("answers", Map.of("performed", performed));
    HttpResponse<String> response =
        by.browser().post("/api/v1/evidence/records/" + evidence + "/readings", json(body));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body());
  }

  /** The requirement is not met, shown by evidence that was read. */
  private UUID failed() {
    ok(propose(world.manager, assessmentId, REQ, "applicability", "applicable", "In scope"));
    UUID evidence = evidence(REQ);
    read(world.assessor, evidence, TODAY, false);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", "finding");
    body.put("proposedValue", "not_satisfied");
    body.put("rationale", "The key review is missing.");
    body.put("evidenceIds", List.of(evidence));
    ok(
        world
            .assessor
            .browser()
            .post(
                "/api/v1/assessments/" + assessmentId + "/requirements/" + REQ + "/proposals",
                json(body),
                Map.of(
                    "If-Match",
                    requirement(world.assessor, assessmentId, REQ).path("etag").asString())));
    return evidence;
  }

  private String findingId(String requirementId) {
    return Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid"
                + " ORDER BY version_no DESC LIMIT 1",
            assessmentId)
        + ":"
        + requirementId;
  }

  private static Map<String, Object> plan(Actor owner) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("recommendation", "Review all keys\nand record it.");
    body.put("securityImpact", "Old keys may stay in use.");
    body.put("priority", "high");
    body.put("affectedComponents", List.of("key-store"));
    body.put("ownerUserId", owner.userId());
    body.put("dueDate", TODAY.plusDays(10).toString());
    body.put("retestRequired", true);
    return body;
  }

  private HttpResponse<String> create(Actor by, Map<String, Object> plan) {
    return by.browser().post("/api/v1/findings/" + findingId(REQ) + "/remediations", json(plan));
  }

  private String created(Actor owner) {
    HttpResponse<String> response = create(world.manager, plan(owner));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body()).path("remediationId").asString();
  }

  private static JsonNode detail(Actor by, String id) {
    JsonNode detail = ok(by.browser().get("/api/v1/remediations/" + id));
    OpenApiSchemas.assertValid("RemediationDetail", detail);
    return detail;
  }

  private static String etag(Actor by, String id) {
    return detail(by, id).path("remediation").path("etag").asString();
  }

  private static HttpResponse<String> report(Actor by, String id, String etag, UUID... proof) {
    return by.browser()
        .post(
            "/api/v1/remediations/" + id + "/closure",
            json(Map.of("closureEvidenceIds", List.of(proof), "comment", "Reviewed all keys.")),
            Map.of("If-Match", etag));
  }

  private static String reported(Actor by, String id, UUID... proof) {
    HttpResponse<String> response = report(by, id, etag(by, id), proof);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
    return Json.read(response.body()).path("reviewId").asString();
  }

  private static HttpResponse<String> change(Actor by, String id, Map<String, Object> changes) {
    return by.browser().patch("/api/v1/remediations/" + id, json(changes), etag(by, id));
  }

  /** Decides although the task is not offered, as a changed client could. */
  private HttpResponse<String> decideAnyway(Actor by, String reviewId, String decision) {
    String etag =
        "\"rt-"
            + Fixtures.text(
                "SELECT row_version::text FROM psc.review_task WHERE id = ?::uuid", reviewId)
            + "\"";
    String body = "{\"decision\":\"" + decision + "\",\"rationale\":\"Reviewed\"}";
    return by.browser()
        .post(
            "/api/v1/reviews/" + reviewId + "/decision",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(), "decideReview", "review_task", reviewId, bound(etag, body))));
  }

  private JsonNode findings(Actor by) {
    JsonNode page = ok(by.browser().get("/api/v1/assessments/" + assessmentId + "/findings"));
    OpenApiSchemas.assertValid("FindingPage", page);
    return page;
  }

  private static JsonNode item(JsonNode page, String requirementId) {
    return page.path("items")
        .valueStream()
        .filter(i -> requirementId.equals(i.path("requirementId").asString()))
        .findFirst()
        .orElseThrow();
  }

  private static String json(Object value) {
    return Passkey.json().writeValueAsString(value);
  }

  private static String code(HttpResponse<String> response) {
    JsonNode body = Json.read(response.body());
    JsonNode violations = body.path("violations");
    return violations.isEmpty()
        ? body.path("code").asString()
        : violations.get(0).path("code").asString();
  }

  // ---------- From the gap to the accepted fix ----------

  @Test
  void aGapIsFixedWithNewProofAndJudgedAgain() throws Exception {
    assertThat(item(findings(world.owner), REQ).path("gapClass").asString())
        .isEqualTo("unresolved_applicability");
    UUID old = failed();
    JsonNode gap = item(findings(world.owner), REQ);
    assertThat(gap.path("gapClass").asString()).isEqualTo("potential_weakness");
    assertThat(gap.path("rationale").asString()).isEqualTo("The key review is missing.");
    assertThat(gap.path("remediation").isNull()).isTrue();

    String id = created(contributor);
    assertThat(create(world.manager, plan(contributor)).statusCode()).isEqualTo(409);
    gap = item(findings(world.owner), REQ);
    assertThat(gap.path("remediation").path("remediationId").asString()).isEqualTo(id);
    assertThat(requirement(world.owner, assessmentId, REQ).path("remediation").asString())
        .isEqualTo("open");
    // The status follows the measure only.
    HttpResponse<String> beside =
        propose(world.manager, assessmentId, REQ, "remediation", "closed", "Done");
    assertThat(code(beside)).isEqualTo("REMEDIATION_TRACKED");

    // What was handed in before the measure opened proves nothing about the fix.
    assertThat(code(report(contributor, id, etag(contributor, id), old)))
        .isEqualTo("PROOF_TOO_OLD");
    assertThat(code(report(contributor, id, etag(contributor, id), evidence("SDS-1.1"))))
        .isEqualTo("PROOF_NOT_FOUND");
    UUID proof = evidence(REQ);
    assertThat(detail(contributor, id).path("proof").size()).isEqualTo(1);
    String review = reported(contributor, id, proof);
    assertThat(code(report(contributor, id, etag(contributor, id), proof)))
        .isEqualTo("CLOSURE_PENDING");

    // Nobody read it; then it shows that the review is still missing; then an older record.
    assertThat(code(decide(world.manager2, review, "approve")))
        .isEqualTo("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    read(world.assessor, proof, TODAY, false);
    assertThat(code(decide(world.manager2, review, "approve")))
        .isEqualTo("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    read(world.assessor, proof, TODAY.minusDays(5), true);
    assertThat(code(decide(world.manager2, review, "approve")))
        .isEqualTo("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    assertThat(proofState(review)).isEqualTo("not_enough");
    read(world.assessor, proof, TODAY, true);
    assertThat(proofState(review)).isEqualTo("enough");
    HttpResponse<String> accepted = decide(world.manager2, review, "approve");
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);

    JsonNode done = detail(contributor, id);
    assertThat(done.path("remediation").path("status").asString()).isEqualTo("closed");
    assertThat(done.path("remediation").path("mayReport").asBoolean()).isFalse();
    assertThat(done.path("history").valueStream().map(h -> h.path("kind").asString()).toList())
        .containsExactly("created", "submitted", "accepted");
    JsonNode now = requirement(world.assessor, assessmentId, REQ);
    assertThat(now.path("remediation").asString()).isEqualTo("closed");
    assertThat(now.path("finding").asString()).isEqualTo("assessment_in_progress");
    assertThat(code(change(world.manager, id, Map.of("priority", "low"))))
        .isEqualTo("REMEDIATION_CLOSED");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE event_type = 'remediation.completed'"
                    + " AND subject_id = ?",
                id))
        .isEqualTo(1);
  }

  /** An attempt that failed does not block the next one, and nobody has to alter its answer. */
  @Test
  void aSecondAttemptCanSucceed() throws Exception {
    failed();
    String id = created(contributor);
    UUID first = evidence(REQ);
    read(world.assessor, first, TODAY, false);
    String rejected = reported(contributor, id, first);
    assertThat(decide(world.manager2, rejected, "reject").statusCode()).isEqualTo(200);
    UUID second = evidence(REQ);
    read(world.assessor, second, TODAY, true);
    // Named again, the first file counts again.
    String both = reported(contributor, id, first, second);
    assertThat(proofState(both)).isEqualTo("not_enough");
    ok(change(world.manager, id, Map.of("status", "in_progress")));
    UUID unread = evidence(REQ);
    String withUnread = reported(contributor, id, second, unread);
    assertThat(proofState(withUnread)).as("all named proof is read").isEqualTo("not_enough");
    ok(change(world.manager, id, Map.of("status", "in_progress")));
    String review = reported(contributor, id, second);
    HttpResponse<String> accepted = decide(world.manager2, review, "approve");
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(judge(second)).isEqualTo("sufficient");
    // The reviewer of each report keeps seeing that report.
    assertThat(names(rejected, "proof")).hasSize(1);
    assertThat(names(both, "proof")).hasSize(2);
    assertThat(names(review, "not_named_unread")).hasSize(1);
    assertThat(names(review, "proof_state")).isEmpty();
    JsonNode items =
        ok(world
                .assessor
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/requirements/" + REQ + "/evidence"))
            .path("items");
    assertThat(
            items
                .valueStream()
                .filter(i -> i.path("counts").asBoolean())
                .map(i -> i.path("evidenceId").asString())
                .toList())
        .containsExactlyInAnyOrder(second.toString(), unread.toString());
  }

  private List<String> names(String reviewId, String name) {
    return ok(world.manager2.browser().get("/api/v1/reviews/" + reviewId))
        .path("details")
        .valueStream()
        .filter(d -> name.equals(d.path("name").asString()))
        .map(d -> d.path("value").asString())
        .toList();
  }

  /** Reading the proof and accepting it at the same moment is not possible either. */
  @Test
  void whoReadsTheProofMeanwhileCannotAcceptIt() throws Exception {
    failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    String review = reported(contributor, id, proof);
    read(world.assessor, proof, TODAY, true);
    try (var c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (var s = c.createStatement()) {
        // Another answer of the reviewer that is not committed yet, holding the row as Core does.
        s.execute("SET LOCAL session_replication_role = replica");
        s.execute(
            "SELECT 1 FROM psc.requirement_status WHERE requirement_id = '"
                + REQ
                + "'"
                + " AND tenant_id = '"
                + world.tenant.id()
                + "' FOR UPDATE");
        assertThat(
                s.executeUpdate(
                    "INSERT INTO psc.evidence_reading ("
                        + COLUMNS
                        + ", id, recorded_by) SELECT "
                        + COLUMNS
                        + ", gen_random_uuid(), '"
                        + world.assessor2.userId()
                        + "'"
                        + " FROM psc.evidence_reading WHERE tenant_id = '"
                        + world.tenant.id()
                        + "' ORDER BY seq DESC LIMIT 1"))
            .isEqualTo(1);
        var decision =
            CompletableFuture.supplyAsync(() -> decide(world.assessor2, review, "approve"));
        Thread.sleep(1500); // the decision passes its first check and waits for the row
        assertThat(decision).isNotDone();
        c.commit();
        HttpResponse<String> answer = decision.join();
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(403);
        assertThat(code(answer)).isEqualTo("SOD_VIOLATION");
      }
    }
  }

  /** The answers from before the repair do not contradict the new ones forever. */
  @Test
  void afterTheRepairTheRequirementCanBeSatisfied() throws Exception {
    UUID old = failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    read(world.assessor, proof, TODAY, true);
    assertThat(judge(proof)).as("before the acceptance").isNotEqualTo("sufficient");
    HttpResponse<String> accepted =
        decide(world.manager2, reported(contributor, id, proof), "approve");
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(judge(old)).as("the old evidence alone").isNotEqualTo("sufficient");
    assertThat(judge(proof)).isEqualTo("sufficient");
    assertThat(conclude("finding", "satisfied", proof)).isEqualTo("satisfied");
    // Whoever accepted the repair concluded nothing yet.
    HttpResponse<String> confirmed = AssessmentWorld.accept(world.manager2, assessmentId, REQ);
    assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
    // What comes in after the repair and says the opposite counts again.
    read(world.assessor, evidence(REQ), TODAY, false);
    assertThat(judge(proof)).isEqualTo("insufficient");
  }

  private String judge(UUID cited) {
    return conclude("evidenceValidation", "sufficient", cited);
  }

  private String conclude(String dimension, String value, UUID cited) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", dimension);
    body.put("proposedValue", value);
    body.put("rationale", "Judged again.");
    body.put("evidenceIds", List.of(cited));
    HttpResponse<String> response =
        world
            .assessor
            .browser()
            .post(
                "/api/v1/assessments/" + assessmentId + "/requirements/" + REQ + "/proposals",
                json(body),
                Map.of(
                    "If-Match",
                    requirement(world.assessor, assessmentId, REQ).path("etag").asString()));
    return Json.read(response.body()).path("resultingValue").asString("refused");
  }

  private String proofState(String reviewId) {
    return ok(world.manager2.browser().get("/api/v1/reviews/" + reviewId))
        .path("details")
        .valueStream()
        .filter(d -> "proof_state".equals(d.path("name").asString()))
        .map(d -> d.path("value").asString())
        .findFirst()
        .orElseThrow();
  }

  @Test
  void newEvidenceThatSaysTheOppositeStopsTheAcceptance() throws Exception {
    failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    UUID other = evidence(REQ);
    String review = reported(contributor, id, proof);
    read(world.assessor, proof, TODAY, true);
    read(world.assessor, other, TODAY, false);
    assertThat(code(decide(world.manager2, review, "approve")))
        .isEqualTo("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
  }

  // ---------- Who decides ----------

  @Test
  void nobodyInvolvedAcceptsTheFix() throws Exception {
    failed();
    // Responsible at first, then somebody else is; stays involved.
    String id = created(world.manager2);
    assertThat(change(world.manager, id, Map.of("ownerUserId", contributor.userId())).statusCode())
        .isEqualTo(200);
    // Changed what has to be done.
    Actor security = world.actor("security_manager");
    assertThat(change(security, id, Map.of("recommendation", "Less")).statusCode()).isEqualTo(200);
    UUID proof = evidence(REQ);
    String review = reported(contributor, id, proof);
    read(world.assessor, proof, TODAY, true);
    // Created it; was responsible; read the proof; changed it.
    for (Actor involved : List.of(world.manager, world.manager2, world.assessor, security)) {
      assertThat(refusal(involved, review)).isEqualTo("SOD_VIOLATION");
      assertThat(decideAnyway(involved, review, "approve").statusCode()).isEqualTo(403);
    }
    assertThat(
            contributor
                .browser()
                .post(
                    "/api/v1/reviews/" + review + "/decision",
                    "{\"decision\":\"approve\",\"rationale\":\"Mine\"}",
                    Map.of("If-Match", "\"rt-1\""))
                .statusCode())
        .isEqualTo(403);
    assertThat(requirement(world.owner, assessmentId, REQ).path("remediation").asString())
        .isEqualTo("closure_submitted");
    assertThat(decide(world.assessor2, review, "approve").statusCode()).isEqualTo(200);
  }

  private static String refusal(Actor by, String reviewId) {
    return ok(by.browser().get("/api/v1/reviews/" + reviewId)).path("refusal").asString("null");
  }

  @Test
  void aRejectedFixIsOpenAgainAndTheReportCanBeTakenBack() throws Exception {
    failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    String first = reported(contributor, id, proof);
    assertThat(decide(world.assessor2, first, "reject").statusCode()).isEqualTo(200);
    assertThat(detail(contributor, id).path("remediation").path("status").asString())
        .isEqualTo("open");
    String second = reported(contributor, id, proof);
    assertThat(code(change(world.manager, id, Map.of("priority", "low"))))
        .isEqualTo("CLOSURE_PENDING");
    ok(change(world.manager, id, Map.of("status", "in_progress")));
    assertThat(Fixtures.text("SELECT status FROM psc.review_task WHERE id = ?::uuid", second))
        .isEqualTo("cancelled");
    assertThat(requirement(world.owner, assessmentId, REQ).path("remediation").asString())
        .isEqualTo("in_progress");
    assertThat(
            detail(world.owner, id)
                .path("history")
                .valueStream()
                .map(h -> h.path("kind").asString())
                .toList())
        .containsExactly("created", "submitted", "rejected", "submitted", "changed");
  }

  // ---------- Who may see and change ----------

  @Test
  void eachRoleMayDoWhatThePlanSays() throws Exception {
    failed();
    String id = created(contributor);
    Actor auditor = world.actor("readonly_auditor");
    Actor security = world.actor("security_manager");
    Actor external = world.actor("external_assessor");
    Actor otherContributor = world.actor("evidence_contributor");
    String base = "/api/v1/assessments/" + assessmentId;
    Set<Actor> readers =
        Set.of(world.manager, world.owner, world.assessor, auditor, security, external);
    Set<Actor> changers = Set.of(world.manager, world.owner, security);
    for (Actor a :
        List.of(
            world.manager,
            world.owner,
            world.assessor,
            auditor,
            security,
            external,
            world.admin,
            otherContributor,
            world.actor("lab_reviewer"))) {
      boolean reads = readers.contains(a);
      assertThat(a.browser().get(base + "/findings").statusCode()).isEqualTo(reads ? 200 : 403);
      assertThat(ok(a.browser().get(base + "/remediations")).path("items").size())
          .isEqualTo(reads ? 1 : 0);
      assertThat(a.browser().get("/api/v1/remediations/" + id).statusCode())
          .isEqualTo(reads ? 200 : 404);
      boolean changes = changers.contains(a);
      assertThat(a.browser().get(base + "/remediation-owners").statusCode())
          .isEqualTo(changes ? 200 : 403);
      // A measure is open already, so whoever may create one gets a conflict.
      assertThat(create(a, plan(contributor)).statusCode()).isEqualTo(changes ? 409 : 403);
      assertThat(
              a.browser()
                  .patch("/api/v1/remediations/" + id, "{\"priority\":\"high\"}", "\"rm-0\"")
                  .statusCode())
          .isEqualTo(changes ? 412 : 403);
    }
    assertThat(detail(world.owner, id).path("remediation").path("mayChange").asBoolean()).isTrue();
    assertThat(detail(auditor, id).path("remediation").path("mayReport").asBoolean()).isFalse();
    // Not responsible, and no manager.
    UUID proof = evidence(REQ);
    assertThat(report(world.assessor, id, etag(world.owner, id), proof).statusCode())
        .isEqualTo(403);
    assertThat(report(otherContributor, id, etag(world.owner, id), proof).statusCode())
        .isEqualTo(404);

    JsonNode mine = ok(contributor.browser().get(base + "/remediations"));
    OpenApiSchemas.assertValid("RemediationPage", mine);
    assertThat(mine.path("items").get(0).path("ownedByMe").asBoolean()).isTrue();
    assertThat(mine.path("items").get(0).path("mayReport").asBoolean()).isTrue();
    // Another company, and somebody of another product of the same company.
    Actor stranger = new AssessmentWorld(port, artifacts, "sds-1").manager;
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (Actor outside : List.of(stranger, elsewhere)) {
      for (String path :
          List.of(
              base + "/findings",
              base + "/remediations",
              base + "/remediation-owners",
              "/api/v1/remediations/" + id)) {
        assertThat(outside.browser().get(path).statusCode()).as(path).isEqualTo(404);
      }
      assertThat(create(outside, plan(outside)).statusCode()).isEqualTo(404);
      assertThat(
              outside
                  .browser()
                  .patch("/api/v1/remediations/" + id, "{\"priority\":\"low\"}", "\"rm-1\"")
                  .statusCode())
          .isEqualTo(404);
      assertThat(report(outside, id, "\"rm-1\"", proof).statusCode()).isEqualTo(404);
    }
    assertThat(code(create(world.manager, plan(stranger))))
        .isIn("OWNER_NOT_ELIGIBLE", "REMEDIATION_ALREADY_OPEN");
    assertThat(code(change(world.manager, id, Map.of("ownerUserId", stranger.userId()))))
        .isEqualTo("OWNER_NOT_ELIGIBLE");
    assertThat(code(change(world.manager, id, Map.of("ownerUserId", auditor.userId()))))
        .isEqualTo("OWNER_NOT_ELIGIBLE");
  }

  @Test
  void onlyValidPlansAreStored() throws Exception {
    // Nothing is known to be wrong yet.
    assertThat(code(create(world.manager, plan(contributor)))).isEqualTo("NOTHING_TO_FIX");
    failed();
    String card = "4111 1111 " + "1111 1111";
    for (String field : List.of("recommendation", "securityImpact")) {
      Map<String, Object> body = plan(contributor);
      body.put(field, "Rotate " + card);
      assertThat(code(create(world.manager, body))).isEqualTo("TEXT_PROHIBITED_DATA");
      body.put(field, "Then we are certified");
      assertThat(code(create(world.manager, body)))
          .isEqualTo("GUARDRAIL_G13_RESTRICTED_VOCABULARY");
      body.put(field, " \n ");
      assertThat(create(world.manager, body).statusCode()).isEqualTo(400);
      body.put(field, "a\u202eb");
      assertThat(create(world.manager, body).statusCode()).isEqualTo(400);
    }
    Map<String, Object> body = plan(contributor);
    body.put("affectedComponents", List.of("db " + card));
    assertThat(code(create(world.manager, body))).isEqualTo("TEXT_PROHIBITED_DATA");
    // Nor in pieces over several entries; addresses are no pieces of a number.
    body.put("affectedComponents", List.of("4111 1111", "1111 1111"));
    assertThat(code(create(world.manager, body))).isEqualTo("TEXT_PROHIBITED_DATA");
    body.put("affectedComponents", List.of("db 41111111", "11111111"));
    assertThat(code(create(world.manager, body))).isEqualTo("TEXT_PROHIBITED_DATA");
    body.put("affectedComponents", List.of("PCI", "certified"));
    assertThat(code(create(world.manager, body))).isEqualTo("GUARDRAIL_G13_RESTRICTED_VOCABULARY");
    body.put("affectedComponents", List.of());
    assertThat(create(world.manager, body).statusCode()).isEqualTo(400);
    body = plan(contributor);
    body.put("dueDate", TODAY.minusDays(2).toString());
    assertThat(code(create(world.manager, body))).isEqualTo("DUE_DATE_PAST");
    body = plan(contributor);
    body.put("recommendation", "x".repeat(4000));
    assertThat(create(world.manager, body).statusCode()).isEqualTo(201);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND details::text"
                    + " LIKE '%4111%'",
                world.tenant.id()))
        .isZero();
  }

  @Test
  void changesAndReportsAreCheckedLikeTheFirstPlan() throws Exception {
    failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    String password = "Winter" + "2027!";
    for (String text : List.of("Rotate 4111 1111 " + "1111 1111", "The password is " + password)) {
      for (String field : List.of("recommendation", "securityImpact")) {
        assertThat(code(change(world.manager, id, Map.of(field, text))))
            .isEqualTo("TEXT_PROHIBITED_DATA");
      }
      assertThat(code(change(world.manager, id, Map.of("affectedComponents", List.of(text)))))
          .isEqualTo("TEXT_PROHIBITED_DATA");
      HttpResponse<String> reported =
          contributor
              .browser()
              .post(
                  "/api/v1/remediations/" + id + "/closure",
                  json(Map.of("closureEvidenceIds", List.of(proof), "comment", text)),
                  Map.of("If-Match", etag(contributor, id)));
      assertThat(code(reported)).isEqualTo("TEXT_PROHIBITED_DATA");
      assertThat(reported.body()).doesNotContain(password).doesNotContain("4111");
    }
  }

  @Test
  void aCriticalRequirementSaysThatFilesAreNotEnough() throws Exception {
    ok(propose(world.manager, assessmentId, "SDS-1.1", "applicability", "applicable", "In scope"));
    ok(propose(world.assessor, assessmentId, "SDS-1.1", "finding", "missing_evidence", "None yet"));
    assertThat(item(findings(world.owner), "SDS-1.1").path("gapClass").asString())
        .isEqualTo("missing_evidence");
    HttpResponse<String> response =
        world
            .manager
            .browser()
            .post(
                "/api/v1/findings/" + findingId("SDS-1.1") + "/remediations",
                json(plan(contributor)));
    String id = Json.read(response.body()).path("remediationId").asString();
    JsonNode detail = detail(contributor, id);
    assertThat(detail.path("needsSystemEvidence").asBoolean()).isTrue();
    assertThat(detail.path("expectedEvidence").get(0).path("definitionId").asString())
        .isEqualTo("SDS-EV-ENC");
  }

  // ---------- At the same time, closed and new versions ----------

  @Test
  void twoReportsAtTheSameTimeRaiseOneReview() throws Exception {
    failed();
    String id = created(contributor);
    UUID proof = evidence(REQ);
    String etag = etag(contributor, id);
    var a = CompletableFuture.supplyAsync(() -> report(contributor, id, etag, proof));
    var b = CompletableFuture.supplyAsync(() -> report(world.owner, id, etag, proof));
    assertThat(List.of(a.join().statusCode(), b.join().statusCode()))
        .containsExactlyInAnyOrder(202, 412);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.review_task WHERE assessment_id = ?::uuid"
                    + " AND kind = 'remediation_closure'",
                assessmentId))
        .isEqualTo(1);
  }

  @Test
  void aNewVersionTakesTheOpenMeasureOver() throws Exception {
    failed();
    String id = created(world.manager2);
    String opened = detail(world.owner, id).path("remediation").path("openedAt").asString();
    HttpResponse<String> requested =
        world
            .owner
            .browser()
            .post("/api/v1/assessments/" + assessmentId + "/versions", "{\"reason\":\"Again\"}");
    if (requested.statusCode() == 403) {
      requested =
          world
              .manager
              .browser()
              .post("/api/v1/assessments/" + assessmentId + "/versions", "{\"reason\":\"Again\"}");
    }
    assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
    HttpResponse<String> approved =
        decide(world.manager2, Json.read(requested.body()).path("reviewId").asString(), "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);

    JsonNode before = detail(world.owner, id).path("remediation");
    assertThat(before.path("versionClosed").asBoolean()).isTrue();
    assertThat(before.path("mayChange").asBoolean()).isFalse();
    assertThat(code(change(world.manager, id, Map.of("priority", "low"))))
        .isEqualTo("VERSION_IMMUTABLE");
    JsonNode now =
        ok(world.owner.browser().get("/api/v1/assessments/" + assessmentId + "/remediations"))
            .path("items");
    assertThat(now.size()).isEqualTo(1);
    assertThat(now.get(0).path("carriedOver").asBoolean()).isTrue();
    assertThat(now.get(0).path("openedAt").asString()).isEqualTo(opened);
    assertThat(now.get(0).path("remediationId").asString()).isNotEqualTo(id);
    assertThat(requirement(world.owner, assessmentId, REQ).path("remediation").asString())
        .isEqualTo("open");
    assertThat(
            Fixtures.text(
                "SELECT (involved_user_ids @> ARRAY[?, ?]::uuid[])::text FROM psc.remediation"
                    + " WHERE carried_from = ?::uuid",
                world.manager.userId(),
                world.manager2.userId(),
                id))
        .isEqualTo("true");
  }

  // ---------- The database on its own ----------

  @Test
  void theDatabaseRefusesWhatTheRulesForbid() throws Exception {
    UUID old = failed();
    String id = created(contributor);
    String report =
        "UPDATE psc.remediation SET status = 'closure_submitted', proof_evidence_ids ="
            + " ARRAY['%s']::uuid[], row_version = row_version + 1 WHERE id = '"
            + id
            + "'";
    assertThatThrownBy(() -> asApp(contributor.userId(), report.formatted(old)))
        .hasStackTraceContaining("remediation_proof");
    String close =
        "UPDATE psc.remediation SET status = 'closed', closed_at = now(), closed_by = '%s',"
            + " row_version = row_version + 1 WHERE id = '"
            + id
            + "'";
    assertThatThrownBy(
            () -> asApp(world.assessor2.userId(), close.formatted(world.assessor2.userId())))
        .isInstanceOf(SQLException.class);
    UUID proof = evidence(REQ);
    reported(contributor, id, proof);
    // Whoever is involved, and somebody else's name.
    for (UUID[] who :
        List.of(
            new UUID[] {contributor.userId(), contributor.userId()},
            new UUID[] {world.manager.userId(), world.manager.userId()},
            new UUID[] {contributor.userId(), world.assessor2.userId()})) {
      assertThatThrownBy(() -> asApp(who[0], close.formatted(who[1])))
          .hasStackTraceContaining("remediation_closure");
    }
    assertThatThrownBy(() ->
            asApp(
                world.manager.userId(),
                "UPDATE psc.remediation SET involved_user_ids = ARRAY[owner_user_id],"
                    + " row_version = row_version + 1 WHERE id = '"
                    + id
                    + "'"))
        .hasStackTraceContaining("remediation_invalid");
    assertThatThrownBy(
            () -> asApp(world.manager.userId(), "UPDATE psc.remediation SET opened_at = now()"))
        .hasStackTraceContaining("permission denied");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.remediation_event SET comment = 'x' WHERE remediation_id = ?::uuid",
                id))
        .hasStackTraceContaining("append_only");
    assertThatThrownBy(() -> Fixtures.exec("DELETE FROM psc.remediation WHERE id = ?::uuid", id))
        .isInstanceOf(Exception.class);
  }

  /** As Core's connection, with the tenant and user bound but without Core's own checks. */
  private void asApp(UUID user, String sql) throws SQLException {
    try (var c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (var s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        s.execute("SELECT set_config('app.user_id', '" + user + "', true)");
        s.executeUpdate(sql);
      } finally {
        c.rollback();
      }
    }
  }

  // ---------- Completion ----------

  @Test
  void completingWithUnreadEvidenceNeedsAConfirmation() throws Exception {
    assessmentId = world.readySds1();
    evidence("SDS-1.1", REQ);
    JsonNode progress =
        ok(world.manager.browser().get("/api/v1/assessments/" + assessmentId + "/progress"));
    OpenApiSchemas.assertValid("AssessmentProgress", progress);
    // SDS-1.2 does not apply, so its evidence does not matter.
    List<String> unread = new ArrayList<>();
    progress.path("unreadEvidence").forEach(u -> unread.add(u.path("requirementId").asString()));
    assertThat(unread).containsExactly("SDS-1.1");
    assertThat(code(AssessmentWorld.complete(world.manager, assessmentId)))
        .isEqualTo("UNREAD_EVIDENCE");
    HttpResponse<String> done =
        AssessmentWorld.complete(world.manager, assessmentId, "{\"despiteUnreadEvidence\":true}");
    assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
  }
}
