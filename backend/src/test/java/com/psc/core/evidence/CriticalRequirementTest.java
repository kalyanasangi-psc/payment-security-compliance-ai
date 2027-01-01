package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.EvidenceIntake.ScanFinding;
import com.psc.core.evidence.EvidenceIntake.ScanReport;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Collected values as suggestions, the confirmation of critical results by a second person (V36,
 * ADR-0025 amendment 5) and the findings of scanner reports. The collector is played by the test.
 */
class CriticalRequirementTest extends CollectionHttpTest {

  private static final String BUILD = "SDS-2.2";
  private static final String RULES = "SDS-2.1";
  private static final String PASSED =
      "{\"checks\":[{\"check\":\"code scan\",\"result\":\"success\"}]}";

  /** The whole pack: its second chapter is critical. */
  @Override
  AssessmentWorld newWorld() throws Exception {
    return new AssessmentWorld(port, artifacts, "sds-1", UnaryOperator.identity());
  }

  // ---------- Steps ----------

  private static String collectedFile(String data, String... notRead) {
    ArrayNode missing = Passkey.json().createArrayNode();
    for (String part : notRead) {
      missing.addObject().put("part", part).put("reason", "no_permission");
    }
    return "{\"format\":\"json\",\"units\":[{\"name\":\"\",\"format\":\"json\",\"content\":"
        + "{\"format\":\"psc-collected-1\",\"data\":"
        + data
        + ",\"notRead\":"
        + missing
        + "}}]}";
  }

  /** Runs a planned collection whose cleaned file is {@code document}. */
  private UUID read(String connection, String plan, String document) throws Exception {
    started(start(world.manager2, connection, plan));
    JsonNode job = claim();
    status(result(job, document), 200);
    UUID upload = uploadOf(job);
    String hash = EvidenceFlow.sha256(document);
    intake.received(upload, hash, document.length());
    intake.scanned(upload, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
    intake.parsed(upload, "parser-1.0.0", EvidenceFlow.intermediate(upload), hash);
    return accepted(upload, document, hash, List.of()).evidenceId();
  }

  private EvidenceIntake.Result accepted(
      UUID upload, String document, String original, List<ScanReport> scans) throws Exception {
    EvidenceIntake.Cleaned c = EvidenceFlow.cleaned(world.tenant.id(), upload);
    Path file = CLEANED_FILES.resolve(c.objectKey());
    Files.createDirectories(file.getParent());
    Files.writeString(file, document);
    return intake.accepted(
        upload,
        new EvidenceIntake.Cleaned(
            c.objectKey(),
            EvidenceFlow.sha256(document),
            c.classification(),
            c.dlpOutcome(),
            c.rulesetVersion(),
            c.redactionCount(),
            c.categories(),
            c.transformations(),
            original,
            c.inputSha256(),
            scans));
  }

  private String planOf(String connection, String capability, String... requirements) {
    return ok(planFor(world.manager2, connection, assessmentId, capability, "manual", requirements))
        .path("planId")
        .asString();
  }

  private JsonNode suggestions(Actor by, String requirementId) {
    JsonNode body =
        ok(
            by.browser()
                .get(
                    "/api/v1/assessments/"
                        + assessmentId
                        + "/requirements/"
                        + requirementId
                        + "/collected-answers"));
    OpenApiSchemas.assertValidResponse("listCollectedAnswers", "200", body);
    return body.path("items");
  }

  private static HttpResponse<String> answer(
      Actor by, UUID evidence, int version, String definition, Map<String, Object> answers) {
    return by.browser()
        .post(
            "/api/v1/evidence/records/" + evidence + "/readings",
            Passkey.json()
                .writeValueAsString(
                    body(
                        "evidenceVersion", version,
                        "definitionId", definition,
                        "evidenceDate", LocalDate.now(ZoneOffset.UTC).toString(),
                        "procedureTypes", List.of("configuration_evidence"),
                        "answers", answers)));
  }

  private JsonNode propose(
      Actor by, String requirementId, String dimension, String value, UUID... cited) {
    return ok(
        by.browser()
            .post(
                "/api/v1/assessments/"
                    + assessmentId
                    + "/requirements/"
                    + requirementId
                    + "/proposals",
                Passkey.json()
                    .writeValueAsString(
                        body(
                            "dimension",
                            dimension,
                            "proposedValue",
                            value,
                            "rationale",
                            "Read from the connected system.",
                            "evidenceIds",
                            List.of(cited))),
                Map.of(
                    "If-Match",
                    requirement(by, assessmentId, requirementId).path("etag").asString())));
  }

  private String finding(String requirementId) {
    return requirement(world.manager, assessmentId, requirementId).path("finding").asString();
  }

  /** The assessor concludes that the build requirement is met; returns the raised review. */
  private String concluded(UUID evidence, int version) {
    status(answer(world.assessor, evidence, version, "SDS-EV-BUILD", Map.of("passed", true)), 201);
    propose(world.assessor, BUILD, "evidenceValidation", "sufficient", evidence);
    JsonNode verdict = propose(world.assessor, BUILD, "finding", "satisfied", evidence);
    assertThat(verdict.path("verdict").asString()).as(verdict.toString()).isEqualTo("escalated");
    assertThat(finding(BUILD)).isEqualTo("assessor_review_required");
    return verdict.path("reviewId").asString();
  }

  private String connected;
  private String planned;

  /** The build requirement applies and its passed checks were read from GitHub. */
  private UUID builds() throws Exception {
    connected = verified();
    planned = planOf(connected, "github.build_checks", BUILD);
    propose(world.manager, BUILD, "applicability", "applicable");
    return read(connected, planned, collectedFile(PASSED));
  }

  private String blockers() {
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'final_review'"
            + " WHERE assessment_id = ?::uuid",
        assessmentId);
    String refused = AssessmentWorld.complete(world.manager, assessmentId).body();
    assertThat(refused).contains("GUARDRAIL_G12"); // the other requirements are still open
    return refused;
  }

  @Autowired private com.psc.core.evidence.internal.LookAgainRuns looks;

  @Test
  void aChangedCollectedValueAsksForAnotherLookAndChangesNothing() throws Exception {
    UUID evidence = builds();
    concluded(evidence, 1);
    String before = finding(BUILD);
    looks.deliver();
    assertThat(changedValues()).isZero();
    // The same value again needs no look; a different one does, once.
    read(connected, planned, collectedFile(PASSED.replace("code scan", "nightly scan")));
    looks.deliver();
    assertThat(changedValues()).isZero();
    read(connected, planned, collectedFile(PASSED.replace("success", "failure")));
    looks.deliver();
    looks.aDayLater();
    assertThat(changedValues()).isEqualTo(1);
    assertThat(finding(BUILD)).isEqualTo(before);
    // Answered for the new file: settled.
    status(answer(world.assessor, evidence, 3, "SDS-EV-BUILD", Map.of("passed", false)), 201);
    assertThat(changedValues()).isZero();
  }

  private long changedValues() {
    return ok(world.assessor.browser().get("/api/v1/assessments/" + assessmentId + "/look-again"))
        .path("items")
        .valueStream()
        .filter(h ->
            h.path("cause").asString().equals("value_changed")
                && h.path("requirementIds").get(0).asString().equals(BUILD))
        .count();
  }

  // ---------- The second person ----------

  @Test
  void aSecondPersonConfirmsACriticalResult() throws Exception {
    UUID evidence = builds();
    JsonNode suggested = suggestions(world.assessor, BUILD).get(0);
    assertThat(suggested.path("answers").path("passed").asBoolean()).isTrue();
    assertThat(suggested.path("provider").asString()).isEqualTo("github");
    String review = concluded(evidence, 1);

    // The task shows what is confirmed.
    JsonNode detail = ok(world.assessor2.browser().get("/api/v1/reviews/" + review));
    OpenApiSchemas.assertValidResponse("getReview", "200", detail);
    assertThat(detail.path("details").toString())
        .contains("passed = true")
        .contains("T4_direct_system_api")
        .contains("as_concluded")
        .contains("\"rules_state\",\"value\":\"enough\"")
        .doesNotContain("answers_differ");

    // Neither who answered and concluded, nor who has another role.
    HttpResponse<String> own = AssessmentWorld.decide(world.assessor, review, "approve");
    assertThat(own.statusCode()).as(own.body()).isEqualTo(403);
    assertThat(AssessmentWorld.decide(world.manager, review, "approve").statusCode())
        .isEqualTo(403);
    assertThat(finding(BUILD)).isEqualTo("assessor_review_required");

    ok(AssessmentWorld.decide(world.assessor2, review, "approve"));
    assertThat(finding(BUILD)).isEqualTo("satisfied");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status s JOIN psc.verification_record v"
                    + " ON v.id = s.verification_id WHERE v.review_id = ?::uuid"
                    + " AND v.verified_by = ? AND cardinality(v.readings) = 1"
                    + " AND cardinality(v.evidence_versions) = 1",
                review,
                world.assessor2.userId()))
        .isEqualTo(1);
    assertThat(blockers()).doesNotContain("CONFIRMATION_OUTDATED").doesNotContain("REPLACED");
  }

  /** The step after the verification waits for the second person, whatever they decide. */
  @Test
  void anOpenConfirmationStopsTheGapAnalysis() throws Exception {
    in("scoping");
    world.updateProfile(assessmentId);
    AssessmentWorld.created(
        AssessmentWorld.scope(
            world.manager,
            assessmentId,
            AssessmentWorld.COMPONENT,
            "in",
            "It stores the demo data"));
    inVerification();
    UUID evidence = builds();
    String review = concluded(evidence, 1);
    HttpResponse<String> stopped =
        AssessmentWorld.transition(world.manager, assessmentId, "gap_analysis");
    assertThat(stopped.statusCode()).as(stopped.body()).isEqualTo(422);
    JsonNode violation = Json.read(stopped.body()).path("violations").get(0);
    assertThat(violation.path("code").asString()).isEqualTo("LIFECYCLE_CONFIRMATIONS_OPEN");
    assertThat(violation.path("message").asString()).startsWith("1 ");
    assertThat(nextStep("gap_analysis")).isEqualTo(violation.toString());

    ok(AssessmentWorld.decide(world.assessor2, review, "reject"));
    assertThat(nextStep("gap_analysis")).isEmpty();
    // Asked again: it stops again, until it is confirmed.
    propose(world.assessor, BUILD, "finding", "assessment_in_progress");
    String again =
        propose(world.assessor, BUILD, "finding", "satisfied", evidence)
            .path("reviewId")
            .asString();
    assertThat(nextStep("gap_analysis")).contains("LIFECYCLE_CONFIRMATIONS_OPEN");
    ok(AssessmentWorld.decide(world.assessor2, again, "approve"));
    AssessmentWorld.move(world.manager, assessmentId, "gap_analysis");
    assertThat(
            Fixtures.text(
                "SELECT h.predicates::text FROM psc.lifecycle_history h"
                    + " JOIN psc.assessment_version v ON v.id = h.version_id"
                    + " WHERE v.assessment_id = ?::uuid AND h.to_state = 'gap_analysis'",
                assessmentId))
        .contains("verifications_recorded", "\"met\"")
        .doesNotContain("not_yet_available");
  }

  private void inVerification() {
    in("verification");
  }

  private void in(String state) {
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = ? WHERE assessment_id = ?::uuid",
        state,
        assessmentId);
  }

  /** The first thing that blocks a step on the page of the assessment; empty if nothing does. */
  private String nextStep(String to) {
    return ok(world.manager.browser().get("/api/v1/assessments/" + assessmentId + "/progress"))
        .path("nextSteps")
        .valueStream()
        .filter(step -> step.path("to").asString().equals(to))
        .findFirst()
        .orElseThrow()
        .path("blocking")
        .valueStream()
        .findFirst()
        .map(JsonNode::toString)
        .orElse("");
  }

  @Test
  void whoeverCollectedOrPlannedDoesNotConfirm() throws Exception {
    Actor planner = world.actor("compliance_manager", "internal_assessor");
    connected = verified();
    planned =
        ok(planFor(planner, connected, assessmentId, "github.build_checks", "manual", BUILD))
            .path("planId")
            .asString();
    propose(world.manager, BUILD, "applicability", "applicable");
    String review = concluded(read(connected, planned, collectedFile(PASSED)), 1);
    HttpResponse<String> refused = AssessmentWorld.decide(planner, review, "approve");
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
    ok(AssessmentWorld.decide(world.assessor2, review, "approve"));
  }

  @Test
  void aConfirmationCountsOnlyForTheEvidenceItWasMadeOn() throws Exception {
    UUID evidence = builds();
    ok(AssessmentWorld.decide(world.assessor2, concluded(evidence, 1), "approve"));

    // The system changed: a new version, and nothing is satisfied silently.
    assertThat(read(connected, planned, collectedFile(PASSED.replace("success", "failure"))))
        .isEqualTo(evidence);
    assertThat(blockers()).contains("EVIDENCE_REPLACED");
    assertThat(suggestions(world.assessor, BUILD).get(0).path("answers").path("passed").asBoolean())
        .isFalse();

    // Fixed: answered and concluded again, it needs another confirmation; the same person may.
    read(connected, planned, collectedFile(PASSED + " "));
    String again = concluded(evidence, 3);
    assertThat(finding(BUILD)).isEqualTo("assessor_review_required");
    ok(AssessmentWorld.decide(world.assessor2, again, "approve"));
    assertThat(finding(BUILD)).isEqualTo("satisfied");
    assertThat(blockers()).doesNotContain("EVIDENCE_REPLACED").doesNotContain("OUTDATED");
  }

  @Test
  void whatComesAfterTheConfirmationMakesItOutdated() throws Exception {
    UUID evidence = builds();
    ok(AssessmentWorld.decide(world.assessor2, concluded(evidence, 1), "approve"));
    // Everything else is done, so the database itself would let the assessment end.
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessmentId);
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'applicable', finding ="
            + " 'not_satisfied' WHERE version_id = ?::uuid AND requirement_id <> ?",
        version,
        BUILD);
    Fixtures.asBefore(
        "UPDATE psc.review_task SET status = 'cancelled' WHERE version_id = ?::uuid"
            + " AND status IN ('open', 'assigned')",
        version);
    String mayEnd =
        "SELECT psc.lifecycle_condition_holds(tenant_id, id, 'G12')::text"
            + " FROM psc.assessment_version WHERE id = ?::uuid";
    assertThat(Fixtures.text(mayEnd, version)).isEqualTo("true");
    // More evidence than was confirmed: the result stays, but the assessment does not end with it.
    EvidenceFlow.accept(
        intake, world.tenant.id(), EvidenceFlow.upload(world.manager, assessmentId, BUILD));
    assertThat(finding(BUILD)).isEqualTo("satisfied");
    assertThat(blockers()).contains("CONFIRMATION_OUTDATED");
    assertThat(Fixtures.text(mayEnd, version)).isEqualTo("false");
    // Another answer opens the finding again at once.
    Actor third = world.actor("internal_assessor");
    status(answer(third, evidence, 1, "SDS-EV-BUILD", Map.of("passed", true)), 201);
    assertThat(finding(BUILD)).isNotEqualTo("satisfied");
  }

  /** Whatever reopens a confirmed result, an earlier confirmation does not close it again. */
  @Test
  void aReopenedResultNeedsAnotherConfirmation() throws Exception {
    UUID evidence = builds();
    ok(AssessmentWorld.decide(world.assessor2, concluded(evidence, 1), "approve"));
    Actor third = world.actor("internal_assessor");
    propose(third, BUILD, "evidenceValidation", "insufficient", evidence);
    assertThat(finding(BUILD)).isNotEqualTo("satisfied");
    for (Actor by : List.of(world.assessor, world.assessor2)) {
      propose(by, BUILD, "evidenceValidation", "sufficient", evidence);
      JsonNode verdict = propose(by, BUILD, "finding", "satisfied", evidence);
      assertThat(verdict.path("verdict").asString()).as(verdict.toString()).isEqualTo("escalated");
      assertThat(finding(BUILD)).isEqualTo("assessor_review_required");
      propose(third, BUILD, "evidenceValidation", "insufficient", evidence);
    }
    // Not even with Core's rights.
    String record =
        Fixtures.text(
            "SELECT id::text FROM psc.verification_record WHERE requirement_id = ?"
                + " AND version_id = (SELECT id FROM psc.assessment_version"
                + " WHERE assessment_id = ?::uuid)",
            BUILD,
            assessmentId);
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.requirement_status SET finding = 'satisfied',"
                    + " evidence_validation = 'sufficient', verification_id = ?::uuid"
                    + " WHERE requirement_id = ? AND version_id = (SELECT id"
                    + " FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
                record,
                BUILD,
                assessmentId))
        .hasStackTraceContaining("verification_missing");
  }

  @Test
  void whoeverConfirmsSeesThatTheProductCouldNotReadTheAnswer() throws Exception {
    connected = verified();
    planned = planOf(connected, "github.build_checks", BUILD);
    propose(world.manager, BUILD, "applicability", "applicable");
    UUID evidence = read(connected, planned, collectedFile(PASSED, "checks of the last commit"));
    String review = concluded(evidence, 1);
    assertThat(
            ok(world.assessor2.browser().get("/api/v1/reviews/" + review))
                .path("details")
                .toString())
        .contains("answers_unread")
        .contains("evidence_date")
        .contains("accepted_on");
  }

  @Test
  void collectedEvidenceIsNotDatedLaterThanItWasRead() throws Exception {
    UUID evidence = builds();
    Fixtures.exec("ALTER TABLE psc.evidence_version DISABLE TRIGGER USER");
    try {
      Fixtures.exec(
          "UPDATE psc.evidence_version SET created_at = created_at - interval '40 days'"
              + " WHERE evidence_id = ?",
          evidence);
    } finally {
      Fixtures.exec("ALTER TABLE psc.evidence_version ENABLE TRIGGER USER");
    }
    status(answer(world.assessor, evidence, 1, "SDS-EV-BUILD", Map.of("passed", true)), 400);
  }

  /** The repair of a critical requirement is proven by what the system says afterwards. */
  @Test
  void aRepairIsProvenByCollectingAgain() throws Exception {
    connected = verified();
    planned = planOf(connected, "github.build_checks", BUILD);
    propose(world.manager, BUILD, "applicability", "applicable");
    UUID evidence = read(connected, planned, collectedFile(PASSED.replace("success", "failure")));
    status(answer(world.assessor, evidence, 1, "SDS-EV-BUILD", Map.of("passed", false)), 201);
    propose(world.assessor, BUILD, "finding", "not_satisfied", evidence);
    assertThat(finding(BUILD)).isEqualTo("not_satisfied");
    String versionId =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessmentId);
    Map<String, Object> plan =
        body(
            "recommendation",
            "Repair the scan of the build.",
            "securityImpact",
            "Weak code may be released.",
            "priority",
            "high",
            "affectedComponents",
            List.of("build"),
            "ownerUserId",
            world.owner.userId(),
            "dueDate",
            LocalDate.now(ZoneOffset.UTC).plusDays(5).toString(),
            "retestRequired",
            true);
    HttpResponse<String> created =
        world
            .manager
            .browser()
            .post(
                "/api/v1/findings/" + versionId + ":" + BUILD + "/remediations",
                Passkey.json().writeValueAsString(plan));
    status(created, 201);
    String measure =
        "/api/v1/remediations/" + Json.read(created.body()).path("remediationId").asString();

    assertThat(read(connected, planned, collectedFile(PASSED))).isEqualTo(evidence);
    status(answer(world.assessor, evidence, 2, "SDS-EV-BUILD", Map.of("passed", true)), 201);
    String etag =
        ok(world.owner.browser().get(measure)).path("remediation").path("etag").asString();
    HttpResponse<String> reported =
        world
            .owner
            .browser()
            .post(
                measure + "/closure",
                Passkey.json()
                    .writeValueAsString(
                        body("closureEvidenceIds", List.of(evidence), "comment", "Repaired.")),
                Map.of("If-Match", etag));
    status(reported, 202);
    ok(
        AssessmentWorld.decide(
            world.assessor2, Json.read(reported.body()).path("reviewId").asString(), "approve"));
    assertThat(ok(world.owner.browser().get(measure)).path("remediation").path("status").asString())
        .isEqualTo("closed");
    assertThat(finding(BUILD)).isEqualTo("assessment_in_progress");
  }

  @Test
  void whatChangedAfterTheConclusionIsNotConfirmed() throws Exception {
    UUID evidence = builds();
    String review = concluded(evidence, 1);
    Actor third = world.actor("internal_assessor");
    status(answer(third, evidence, 1, "SDS-EV-BUILD", Map.of("passed", true)), 201);
    HttpResponse<String> refused = AssessmentWorld.decide(world.assessor2, review, "approve");
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
    assertThat(finding(BUILD)).isNotEqualTo("satisfied");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.verification_record WHERE review_id = ?::uuid", review))
        .isZero();
  }

  @Test
  void theDatabaseTakesNoConfirmationWithoutItsReview() throws Exception {
    UUID evidence = builds();
    String review = concluded(evidence, 1);
    String insert =
        "INSERT INTO psc.verification_record (id, tenant_id, version_id, requirement_id, review_id,"
            + " proposal_id, evidence_versions, readings, verified_by) SELECT gen_random_uuid(),"
            + " t.tenant_id, t.version_id, t.subject_ref, t.id,"
            + " (t.payload ->> 'proposalId')::uuid, '{}', ARRAY[gen_random_uuid()], ?"
            + " FROM psc.review_task t WHERE t.id = ?::uuid";
    for (Actor a : List.of(world.assessor, world.assessor2)) {
      assertThatThrownBy(() -> as(a.userId(), insert, review))
          .hasStackTraceContaining("verification_invalid");
    }
    assertThatThrownBy(() ->
            as(
                world.assessor.userId(),
                "UPDATE psc.requirement_status SET finding = 'satisfied',"
                    + " verification_id = gen_random_uuid() WHERE ? IS NOT NULL"
                    + " AND requirement_id = 'SDS-2.2' AND version_id = (SELECT version_id"
                    + " FROM psc.review_task WHERE id = ?::uuid)",
                review))
        .isInstanceOf(IllegalStateException.class);
  }

  /** The database refuses it as well, whatever Core lets through. */
  @Test
  void theDatabaseTakesNoConfirmationOfOnesOwnWork() throws Exception {
    UUID evidence = builds();
    String review = concluded(evidence, 1);
    for (Actor a : List.of(world.assessor, world.assessor2)) {
      try (var c = Fixtures.superuser();
          var s = c.createStatement()) {
        c.setAutoCommit(false);
        s.execute("SELECT set_config('app.user_id', '" + a.userId() + "', true)");
        s.execute("ALTER TABLE psc.review_task DISABLE TRIGGER USER");
        s.execute(
            "UPDATE psc.review_task SET status = 'decided', decision = 'approve', decided_at ="
                // Its own rule against deciding what one asked for is out of the way.
                + " now(), requested_by = NULL, decided_by = '"
                + a.userId()
                + "' WHERE id = '"
                + review
                + "'");
        String insert =
            "INSERT INTO psc.verification_record (id, tenant_id, version_id, requirement_id,"
                + " review_id, proposal_id, verified_by) SELECT gen_random_uuid(), t.tenant_id,"
                + " t.version_id, t.subject_ref, t.id, (t.payload ->> 'proposalId')::uuid,"
                + " t.decided_by FROM psc.review_task t WHERE t.id = '"
                + review
                + "'";
        if (a == world.assessor) {
          assertThatThrownBy(() -> s.execute(insert)).hasStackTraceContaining("verification_own");
        } else {
          assertThat(s.executeUpdate(insert)).isEqualTo(1);
        }
        c.rollback();
      }
    }
  }

  /** As Core's connection would, with a signed-in user but without Core's own checks. */
  private static void as(UUID user, String sql, String review) {
    try (var connection = Fixtures.superuser();
        var insert = connection.prepareStatement(sql);
        var signedIn = connection.createStatement()) {
      signedIn.execute("SELECT set_config('app.user_id', '" + user + "', false)");
      insert.setObject(1, user);
      insert.setString(2, review);
      insert.executeUpdate();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------- Suggested answers ----------

  @Test
  void whatWasNotReadSuggestsNothing() throws Exception {
    connected = verified();
    planned = planOf(connected, "github.build_checks", BUILD);
    read(connected, planned, collectedFile(PASSED, "checks of the last commit"));
    JsonNode item = suggestions(world.assessor, BUILD).get(0);
    assertThat(item.path("answers").isEmpty()).isTrue();
    assertThat(item.path("notRead").get(0).path("reason").asString()).isEqualTo("no_permission");
    for (String data :
        List.of(
            "{}",
            "{\"checks\":[]}",
            "{\"checks\":[{\"check\":\"unit tests\",\"result\":\"success\"}]}",
            "{\"checks\":[{\"check\":\"code scan\"}]}",
            "{\"checks\":\"code scan\"}")) {
      read(connected, planned, collectedFile(data));
      assertThat(suggestions(world.assessor, BUILD).get(0).path("answers").isEmpty())
          .as(data)
          .isTrue();
    }
  }

  @Test
  void aDifferentAnswerIsShownToWhoeverConfirms() throws Exception {
    UUID evidence = builds();
    read(connected, planned, collectedFile(PASSED.replace("success", "failure")));
    String review = concluded(evidence, 2);
    JsonNode detail = ok(world.assessor2.browser().get("/api/v1/reviews/" + review));
    assertThat(detail.path("details").toString()).contains("answers_differ");
    JsonNode reading =
        ok(world
                .assessor
                .browser()
                .get(
                    "/api/v1/assessments/" + assessmentId + "/requirements/" + BUILD + "/evidence"))
            .path("items")
            .get(0)
            .path("readings")
            .get(0);
    assertThat(reading.path("answers").path("passed").asBoolean()).isTrue();
    assertThat(reading.path("collectedAnswers").path("passed").asBoolean()).isFalse();
  }

  @Test
  void twoSourcesThatDisagreeAreBothMarked() throws Exception {
    builds();
    ObjectNode jenkins = (ObjectNode) Passkey.json().readTree(connectionBody());
    jenkins.put("name", "Build server");
    jenkins.put("provider", "jenkins");
    jenkins.put("baseUrl", "https://jenkins.example.test");
    jenkins.put("resource", "payments");
    jenkins.put("credential", "reader:" + TOKEN);
    String second =
        verified(
            status(connect(security, jenkins.toString()), 201).path("connectionId").asString());
    String plan = planOf(second, "jenkins.steps", BUILD);
    read(
        second,
        plan,
        collectedFile(
            "{\"jobs\":[{\"steps\":[{\"step\":\"Dependency check\",\"ended\":\"FAILURE\"},"
                + "{\"step\":\"Code scan\",\"ended\":\"SUCCESS\"}]}]}"));
    JsonNode items = suggestions(world.assessor, BUILD);
    assertThat(items.size()).isEqualTo(2);
    List<Boolean> values = new ArrayList<>();
    items.forEach(i -> {
      values.add(i.path("answers").path("passed").asBoolean());
      assertThat(i.path("contradicts").get(0).asString()).isEqualTo("passed");
    });
    assertThat(values).containsExactlyInAnyOrder(true, false);
  }

  @Test
  void onlySourcesThePackAcceptsAnswerItsQuestions() throws Exception {
    // An uploaded file does not show the settings of the system.
    UUID uploaded =
        EvidenceFlow.readable(
            intake, world.manager, world.tenant.id(), assessmentId, collectedFile("{}"), RULES);
    HttpResponse<String> refused =
        answer(world.assessor, uploaded, 1, "SDS-EV-RULES", Map.of("approval_required", true));
    assertThat(code(refused, 409)).isEqualTo("SOURCE_NOT_ACCEPTED");
    // Nobody is asked to upload it, and nothing is collected that would not count.
    assertThat(
            world
                .manager
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/evidence-definitions")
                .body())
        .doesNotContain("SDS-EV-RULES");
    HttpResponse<String> plan =
        planFor(world.manager2, verified(), assessmentId, CAPABILITY, "manual", "SDS-1.2");
    assertThat(status(plan, 422).toString()).contains("SOURCE_NOT_ACCEPTED");
  }

  @Test
  void onlyReadersOfTheProductSeeSuggestionsAndFindings() throws Exception {
    UUID evidence = builds();
    String answers =
        "/api/v1/assessments/" + assessmentId + "/requirements/" + BUILD + "/collected-answers";
    String findings = "/api/v1/evidence/records/" + evidence + "/scan-results";
    Actor stranger =
        new AssessmentWorld(port, Files.createTempDirectory("other"), "sds-1").assessor;
    Actor elsewhere = world.actor("internal_assessor");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    Actor leaver = world.actor("internal_assessor");
    Fixtures.revokeAll(leaver.userId());
    for (String path : List.of(answers, findings)) {
      for (Actor a : List.of(world.assessor, world.manager, world.owner)) {
        assertThat(a.browser().get(path).statusCode()).as(path).isEqualTo(200);
      }
      for (Actor a : List.of(world.actor("evidence_contributor"), world.admin)) {
        assertThat(a.browser().get(path).statusCode()).as(path).isEqualTo(403);
      }
      for (Actor a : List.of(stranger, elsewhere)) {
        assertThat(a.browser().get(path).statusCode()).as(path).isEqualTo(404);
      }
      assertThat(leaver.browser().get(path).statusCode()).as(path).isIn(401, 403);
    }
  }

  // ---------- Scanner reports ----------

  @Test
  void theFindingsOfAReportAreShownAndDecideNothing() throws Exception {
    UUID upload = EvidenceFlow.upload(world.manager, assessmentId, BUILD);
    String original = EvidenceFlow.toParsed(intake, upload);
    ScanFinding worst =
        new ScanFinding("CVE-2026-0001", "Demo", "critical", "left", "1.0", "1.1", "app.lock", 3);
    ScanFinding bare = new ScanFinding("DS002", null, "low", null, null, null, null, null);
    ScanReport report =
        new ScanReport(
            "trivy",
            "Trivy",
            "0.70",
            "shop:1.4",
            Instant.parse("2026-11-03T10:00:00Z"),
            false,
            null,
            2,
            1,
            List.of(worst, bare));
    ScanReport empty = new ScanReport("sarif", null, null, null, null, null, null, 0, 0, List.of());
    UUID evidence =
        accepted(upload, collectedFile("{}"), original, List.of(report, empty)).evidenceId();
    JsonNode shown =
        ok(world.assessor.browser().get("/api/v1/evidence/records/" + evidence + "/scan-results"));
    OpenApiSchemas.assertValidResponse("getScanResults", "200", shown);
    JsonNode first = shown.path("reports").get(0);
    assertThat(first.path("scannedAt").asString()).isEqualTo("2026-11-03T10:00:00Z");
    assertThat(first.path("completed").asBoolean(true)).isFalse();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'getScanResults'"
                    + " AND subject_id = ?",
                evidence.toString()))
        .isEqualTo(1);
    assertThat(first.path("items").get(0).path("component").asString()).isEqualTo("left");
    assertThat(first.path("items").get(1).path("title").isNull()).isTrue();
    assertThat(shown.path("reports").get(1).path("tool").isNull()).isTrue();
    assertThat(finding(BUILD)).isEqualTo("not_assessed");
    assertThat(
            ok(world.manager.browser().get("/api/v1/evidence/records/" + evidence))
                .path("trustLevel")
                .asString())
        .isEqualTo("T2_manual_upload");
    // Nothing is added later, not even with Core's rights.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.scan_finding (tenant_id, scan_report_id, finding_no, rule,"
                    + " severity) SELECT tenant_id, id, 9, 'late', 'low' FROM psc.scan_report"
                    + " WHERE tool = 'Trivy' AND tenant_id = ?",
                world.tenant.id()))
        .hasStackTraceContaining("scan_invalid");
  }
}
