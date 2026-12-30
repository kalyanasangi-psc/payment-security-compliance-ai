package com.psc.core.evidence;

import static com.psc.core.evidence.LinkedWorld.LOG;
import static com.psc.core.evidence.LinkedWorld.json;
import static com.psc.core.evidence.LinkedWorld.withdraw;
import static com.psc.core.support.AssessmentWorld.accept;
import static com.psc.core.support.AssessmentWorld.created;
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
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * What happens to results when evidence of a linked assessment is withdrawn (security review of M9
 * part 1): nothing that rests on it stays, and nothing it said still speaks. Synthetic data only.
 */
class SharedEvidenceEndsTest extends IntegrationTest {

  private static final String REQ = "SDS2-LG-1";
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private LinkedWorld w;

  @BeforeEach
  void setUp() throws Exception {
    w = new LinkedWorld(port, artifacts).linked();
    ok(propose(w.world.manager, w.other, REQ, "applicability", "applicable", "Logs are kept."));
  }

  private record Shared(UUID evidence, JsonNode offer) {}

  /** Evidence of the first assessment, accepted by {@code by} for the second and answered. */
  private Shared accepted(Actor by, int retentionDays) {
    UUID evidence = w.evidence(intake);
    JsonNode offer = acceptFor(by, evidence, 1, LOG);
    created(answer(evidence, 1, LOG, retentionDays));
    return new Shared(evidence, offer);
  }

  private JsonNode acceptFor(Actor by, UUID evidence, int version, String definition) {
    return ok(
        LinkedWorld.decide(
            by,
            created(w.offer(w.world.manager, evidence, version, definition)),
            true,
            true,
            null));
  }

  private HttpResponse<String> answer(
      UUID evidence, int version, String definition, int retentionDays) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("evidenceVersion", version);
    body.put("definitionId", definition);
    body.put("evidenceDate", TODAY.toString());
    body.put("procedureTypes", List.of("configuration_evidence"));
    body.put("answers", Map.of("retention_days", retentionDays));
    body.put("assessmentId", w.other);
    return w.world
        .assessor
        .browser()
        .post("/api/v1/evidence/records/" + evidence + "/readings", json(body));
  }

  private JsonNode status() {
    return requirement(w.world.manager, w.other, REQ);
  }

  private JsonNode concluded(String dimension, String value, UUID... evidence) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", dimension);
    body.put("proposedValue", value);
    body.put("rationale", "Checked for this standard.");
    body.put("evidenceIds", List.of(evidence));
    return ok(
        w.world
            .assessor
            .browser()
            .post(
                "/api/v1/assessments/" + w.other + "/requirements/" + REQ + "/proposals",
                json(body),
                Map.of("If-Match", status().path("etag").asString())));
  }

  @Test
  void aSatisfiedResultGoesWithItsEvidence() {
    Shared one = accepted(w.world.assessor, 400);
    concluded("evidenceValidation", "sufficient", one.evidence());
    concluded("finding", "satisfied", one.evidence());
    assertThat(status().path("finding").asString()).isEqualTo("satisfied");
    ok(withdraw(w.world.manager, one.offer()));
    JsonNode after = status();
    assertThat(after.path("finding").asString()).isEqualTo("assessment_in_progress");
    assertThat(after.path("evidenceValidation").asString()).isEqualTo("not_validated");
    assertThat(after.path("evidenceCollection").asString()).isEqualTo("not_requested");
  }

  @Test
  void aNotSatisfiedResultGoesWithItsEvidenceToo() {
    Shared one = accepted(w.world.assessor, 30);
    concluded("finding", "not_satisfied", one.evidence());
    assertThat(status().path("finding").asString()).isEqualTo("not_satisfied");
    ok(withdraw(w.world.manager, one.offer()));
    assertThat(status().path("finding").asString()).isEqualTo("assessment_in_progress");
  }

  @Test
  void aResultThatDidNotRestOnItStays() {
    Shared one = accepted(w.world.assessor, 30);
    concluded("finding", "not_satisfied", one.evidence());
    Shared later = accepted(w.world.assessor, 30);
    ok(withdraw(w.world.manager, later.offer()));
    assertThat(status().path("finding").asString()).isEqualTo("not_satisfied");
    assertThat(status().path("evidenceCollection").asString()).isEqualTo("partially_collected");
  }

  @Test
  void withdrawnAnswersNoLongerContradict() {
    Shared good = accepted(w.world.assessor, 400);
    Shared bad = accepted(w.world.assessor, 30);
    assertThat(
            concluded("evidenceValidation", "sufficient", good.evidence(), bad.evidence())
                .path("resultingValue")
                .asString())
        .isNotEqualTo("sufficient");
    ok(withdraw(w.world.manager, bad.offer()));
    assertThat(
            concluded("evidenceValidation", "sufficient", good.evidence())
                .path("resultingValue")
                .asString())
        .isEqualTo("sufficient");
  }

  /** A measure for a requirement that failed, reported as done; {@code proof} proves it. */
  private record Repair(Shared failed, Shared proof, String measure, String review) {}

  private Repair repair() {
    return repair(() -> List.of(accepted(w.world.assessor, 400)));
  }

  private Repair repair(Supplier<List<Shared>> proving) {
    Shared failed = accepted(w.world.assessor, 30);
    concluded("finding", "not_satisfied", failed.evidence());
    Map<String, Object> plan = new LinkedHashMap<>();
    plan.put("recommendation", "Keep the logs for longer.");
    plan.put("securityImpact", "Events cannot be followed up.");
    plan.put("priority", "high");
    plan.put("affectedComponents", List.of("log-store"));
    plan.put("ownerUserId", w.contributor.userId());
    plan.put("dueDate", TODAY.plusDays(10).toString());
    plan.put("retestRequired", true);
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid", w.other);
    String measure =
        created(
                w.world
                    .manager
                    .browser()
                    .post("/api/v1/findings/" + version + ":" + REQ + "/remediations", json(plan)))
            .path("remediationId")
            .asString();
    List<Shared> proof = proving.get();
    JsonNode detail = ok(w.contributor.browser().get("/api/v1/remediations/" + measure));
    HttpResponse<String> reported =
        w.contributor
            .browser()
            .post(
                "/api/v1/remediations/" + measure + "/closure",
                json(
                    Map.of(
                        "closureEvidenceIds",
                        proof.stream().map(Shared::evidence).toList(),
                        "comment",
                        "Changed the setting.")),
                Map.of("If-Match", detail.path("remediation").path("etag").asString()));
    assertThat(reported.statusCode()).as(reported.body()).isEqualTo(202);
    return new Repair(
        failed, proof.getFirst(), measure, Json.read(reported.body()).path("reviewId").asString());
  }

  @Test
  void aRepairIsNotAcceptedOnWithdrawnProof() {
    Repair repair = repair();
    // Another file would do, but it is not the one that was named.
    accepted(w.world.assessor, 400);
    ok(withdraw(w.world.manager, repair.proof().offer()));
    HttpResponse<String> refused = decide(w.world.manager2, repair.review(), "approve");
    assertThat(refused.body()).contains("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    assertThat(status().path("remediation").asString()).isEqualTo("closure_submitted");
  }

  @Test
  void anAcceptedRepairEndsWithItsProof() {
    Repair repair = repair();
    ok(decide(w.world.manager2, repair.review(), "approve"));
    assertThat(status().path("remediation").asString()).isEqualTo("closed");
    Shared other = accepted(w.world.assessor, 400);
    ok(withdraw(w.world.manager, repair.proof().offer()));
    assertThat(status().path("remediation").asString()).isEqualTo("none");
    // Without the repair, what failed before it speaks again.
    assertThat(
            concluded("evidenceValidation", "sufficient", other.evidence())
                .path("resultingValue")
                .asString())
        .isNotEqualTo("sufficient");
    // It can be repaired again, and the report says that the first repair no longer counts.
    concluded("finding", "not_satisfied", repair.failed().evidence());
    String report = report();
    assertThat(report).as(report).contains("its proof was withdrawn");
  }

  /** Version 2 was accepted too, but it is version 1 that proved the repair. */
  @Test
  void aNewerVersionDoesNotKeepARepairWhoseProofWasWithdrawn() {
    Repair repair = repair();
    ok(decide(w.world.manager2, repair.review(), "approve"));
    UUID evidence = repair.proof().evidence();
    UUID upload =
        UUID.fromString(
            created(EvidenceFlow.replace(w.contributor, w.one, evidence, "SDS-1.2"))
                .path("uploadId")
                .asString());
    EvidenceFlow.readable(
        intake, w.world.tenant.id(), upload, LinkedWorld.CLEANED.replace("400", "401"));
    // It was offered on by itself, like the version before.
    JsonNode newer =
        ok(w.world.assessor.browser().get("/api/v1/assessments/" + w.other + "/shared-evidence"))
            .path("items")
            .get(0);
    assertThat(newer.path("evidenceVersion").asInt()).isEqualTo(2);
    ok(LinkedWorld.decide(w.world.assessor, newer, true, true, null));
    assertThat(status().path("remediation").asString()).isEqualTo("closed");
    ok(withdraw(w.world.manager, repair.proof().offer()));
    assertThat(status().path("remediation").asString()).isEqualTo("none");
  }

  @Test
  void anAcceptanceIsForOneSetOfQuestions() throws Exception {
    w = LinkedWorld.withTwoDefinitions(port, artifacts).linked();
    ok(propose(w.world.manager, w.other, REQ, "applicability", "applicable", "Logs are kept."));
    UUID evidence = w.evidence(intake);
    JsonNode first = acceptFor(w.world.assessor, evidence, 1, LOG);
    created(answer(evidence, 1, LOG, 400));
    JsonNode shown =
        ok(w.world
                .assessor
                .browser()
                .get("/api/v1/assessments/" + w.other + "/requirements/" + REQ + "/evidence"))
            .path("items")
            .get(0)
            .path("definitionIds");
    assertThat(shown.valueStream().map(JsonNode::asString)).containsExactly(LOG);
    HttpResponse<String> other = answer(evidence, 1, LinkedWorld.LOG_TOO, 400);
    assertThat(other.statusCode()).as(other.body()).isIn(400, 422);
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                w.world.assessor.userId(),
                "INSERT INTO psc.evidence_reading (id, tenant_id, evidence_version_id, version_id,"
                    + " definition_id, fact_key, requirement_ids, answers, procedure_types,"
                    + " evidence_date, recorded_by) SELECT gen_random_uuid(), tenant_id,"
                    + " evidence_version_id, version_id, ?, fact_key, requirement_ids, answers,"
                    + " procedure_types, evidence_date, recorded_by FROM psc.evidence_reading"
                    + " WHERE version_id = (SELECT id FROM psc.assessment_version"
                    + " WHERE assessment_id = ?::uuid)",
                LinkedWorld.LOG_TOO,
                w.other))
        .hasMessageContaining("psc:evidence_reading_invalid");

    acceptFor(w.world.assessor2, evidence, 1, LinkedWorld.LOG_TOO);
    created(answer(evidence, 1, LinkedWorld.LOG_TOO, 400));
    concluded("evidenceValidation", "sufficient", evidence);
    concluded("finding", "satisfied", evidence);
    // Both who accepted it took part, not only one of them.
    for (Actor by : List.of(w.world.assessor, w.world.assessor2)) {
      assertThat(accept(by, w.other, REQ).statusCode()).isEqualTo(403);
    }
    // The file still belongs to the requirement, but half of what the result rests on is gone.
    ok(withdraw(w.world.manager, first));
    assertThat(status().path("finding").asString()).isEqualTo("assessment_in_progress");
    assertThat(status().path("evidenceValidation").asString()).isEqualTo("not_validated");
    assertThat(status().path("evidenceCollection").asString()).isNotEqualTo("not_requested");
    assertThat(counting()).isEqualTo(1);
  }

  /** One of two acceptances ended before the repair was accepted: it was no proof of it. */
  @Test
  void aWithdrawalBeforeTheRepairWasAcceptedDoesNotEndIt() throws Exception {
    w = LinkedWorld.withTwoDefinitions(port, artifacts).linked();
    ok(propose(w.world.manager, w.other, REQ, "applicability", "applicable", "Logs are kept."));
    Repair repair =
        repair(() -> {
          Shared both = accepted(w.world.assessor, 400);
          acceptFor(w.world.assessor, both.evidence(), 1, LinkedWorld.LOG_TOO);
          created(answer(both.evidence(), 1, LinkedWorld.LOG_TOO, 400));
          ok(withdraw(w.world.manager, both.offer()));
          return List.of(both, accepted(w.world.assessor, 400));
        });
    ok(decide(w.world.manager2, repair.review(), "approve"));
    String report = report();
    assertThat(report).contains("Closed").doesNotContain("its proof was withdrawn");
  }

  @Test
  void aClosedAssessmentKeepsWhatItRestedOn() {
    Shared one = accepted(w.world.assessor, 400);
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'approved_readiness', immutable_at = now(),"
            + " closed_reason = 'completed' WHERE assessment_id = ?::uuid",
        w.other);
    ok(withdraw(w.world.manager, one.offer()));
    assertThat(counting()).isEqualTo(1);
  }

  /** Both withdrawals began before what they waited for: the order under the locks counts. */
  @Test
  void theOrderCountsAndNotWhenATransactionBegan() throws Exception {
    Repair repair = repair();
    withdrawnByOneWhoBeganBefore(
        repair.proof(), () -> ok(decide(w.world.manager2, repair.review(), "approve")));
    assertThat(report()).contains("its proof was withdrawn");

    Shared one = accepted(w.world.assessor, 400);
    withdrawnByOneWhoBeganBefore(
        one,
        () ->
            Fixtures.exec(
                "UPDATE psc.assessment_version SET lifecycle_state = 'approved_readiness',"
                    + " immutable_at = now(), closed_reason = 'completed'"
                    + " WHERE assessment_id = ?::uuid",
                w.other));
    assertThat(counting(one.evidence())).isEqualTo(1);
  }

  private void withdrawnByOneWhoBeganBefore(Shared shared, Runnable meanwhile) throws Exception {
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT now()");
      meanwhile.run();
      s.execute("SELECT set_config('app.user_id', '" + w.world.manager.userId() + "', true)");
      s.execute(
          "UPDATE psc.evidence_share SET status = 'withdrawn', row_version = row_version + 1,"
              + " withdrawal_reason = 'Meant for another system.', withdrawn_at = now(),"
              + " withdrawn_by = '"
              + w.world.manager.userId()
              + "' WHERE id = '"
              + shared.offer().path("sharedEvidenceId").asString()
              + "'");
      c.commit();
    }
  }

  private String report() {
    HttpResponse<String> made =
        AssessmentWorld.report(w.world.manager, w.other, "remediation_plan");
    return w.world
        .manager
        .browser()
        .get("/api/v1/reports/" + Json.read(made.body()).path("reportId").asString())
        .body();
  }

  /** Answers of the second assessment that count for the requirement. */
  private long counting() {
    return counting(null);
  }

  private long counting(UUID evidence) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.evidence_reading g WHERE g.version_id = (SELECT id FROM"
            + " psc.assessment_version WHERE assessment_id = ?::uuid) AND"
            + " psc.evidence_counts_for(g.tenant_id, g.evidence_version_id, g.version_id,"
            + " g.definition_id, 'SDS2-LG-1') AND (?::uuid IS NULL OR g.evidence_version_id IN"
            + " (SELECT id FROM psc.evidence_version WHERE evidence_id = ?::uuid))",
        w.other,
        evidence,
        evidence);
  }

  @Test
  void aNotSatisfiedResultGoesWithOneOfTwoAcceptances() throws Exception {
    w = LinkedWorld.withTwoDefinitions(port, artifacts).linked();
    ok(propose(w.world.manager, w.other, REQ, "applicability", "applicable", "Logs are kept."));
    UUID evidence = w.evidence(intake);
    JsonNode first = acceptFor(w.world.assessor, evidence, 1, LOG);
    acceptFor(w.world.assessor, evidence, 1, LinkedWorld.LOG_TOO);
    created(answer(evidence, 1, LOG, 30));
    created(answer(evidence, 1, LinkedWorld.LOG_TOO, 30));
    concluded("finding", "not_satisfied", evidence);
    ok(withdraw(w.world.manager, first));
    assertThat(status().path("finding").asString()).isEqualTo("assessment_in_progress");
  }

  @Test
  void whatWasAskedForStaysAskedFor() {
    Shared one = accepted(w.world.assessor, 400);
    created(
        w.world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + w.other + "/evidence-requests",
                json(
                    Map.of(
                        "definitionId",
                        LOG,
                        "ownerUserId",
                        w.contributor.userId(),
                        "dueDate",
                        TODAY.plusDays(7).toString(),
                        "despiteExistingEvidence",
                        true))));
    ok(withdraw(w.world.manager, one.offer()));
    assertThat(status().path("evidenceCollection").asString()).isEqualTo("requested");
  }

  @Test
  void whoeverWithdrawsEvidenceMayStillAcceptALaterResult() {
    Shared wrong = accepted(w.world.assessor, 400);
    ok(withdraw(w.world.assessor2, wrong.offer()));
    Shared right = accepted(w.world.assessor, 400);
    concluded("evidenceValidation", "sufficient", right.evidence());
    concluded("finding", "satisfied", right.evidence());
    ok(accept(w.world.assessor2, w.other, REQ));
  }

  @Test
  void whoeverAcceptedTheEvidenceDoesNotAcceptTheResult() throws Exception {
    Shared one = accepted(w.world.assessor2, 400);
    concluded("evidenceValidation", "sufficient", one.evidence());
    concluded("finding", "satisfied", one.evidence());
    HttpResponse<String> own = accept(w.world.assessor2, w.other, REQ);
    assertThat(own.statusCode()).isEqualTo(403);
    assertThat(own.body()).contains("GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR");
    // The database keeps the same rule for the confirmation of a critical result.
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("CREATE TEMP TABLE confirmation (LIKE psc.verification_record)");
      s.execute(
          "ALTER TABLE confirmation ALTER id DROP NOT NULL, ALTER review_id DROP NOT NULL,"
              + " ALTER proposal_id DROP NOT NULL, ALTER evidence_versions DROP NOT NULL,"
              + " ALTER readings DROP NOT NULL, ALTER created_at DROP NOT NULL");
      s.execute(
          "CREATE TRIGGER judge BEFORE INSERT ON confirmation FOR EACH ROW"
              + " EXECUTE FUNCTION psc.check_shared_evidence_judge()");
      String insert =
          "INSERT INTO confirmation (tenant_id, version_id, requirement_id, verified_by)"
              + " SELECT tenant_id, version_id, '%s', %s FROM psc.evidence_share WHERE evidence_id = '%s'";
      assertThatThrownBy(() -> s.execute(insert.formatted(REQ, "decided_by", one.evidence())))
          .hasStackTraceContaining("psc:verification_own");
      s.execute(insert.formatted(REQ, "offered_by", one.evidence()));
      s.execute(insert.formatted("SDS2-AC-1", "decided_by", one.evidence()));
    }
  }

  @Test
  void theEvidenceRecordNamesOnlyRequirementsOfItsOwnAssessment() {
    Shared one = accepted(w.world.assessor, 400);
    JsonNode record =
        ok(w.world.assessor.browser().get("/api/v1/evidence/records/" + one.evidence()));
    assertThat(
            record
                .at("/mappings/requirements")
                .valueStream()
                .map(m -> m.path("requirementId").asString()))
        .containsExactly("SDS-1.2");
  }

  @Test
  void aFailedOfferDoesNotStopTheFile() {
    UUID evidence = w.evidence(intake);
    created(w.offer(w.world.manager, evidence, 1));
    JsonNode replaced =
        created(
            com.psc.core.evidence.EvidenceFlow.replace(w.contributor, w.one, evidence, "SDS-1.2"));
    String id = w.world.tenant.id().toString();
    Fixtures.exec(
        "CREATE FUNCTION psc.test_refuses() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF"
            + " NEW.tenant_id = '"
            + id
            + "' THEN RAISE EXCEPTION 'broken'; END IF; RETURN NEW; END $$");
    try {
      Fixtures.exec(
          "CREATE TRIGGER aa_test_refuses BEFORE INSERT ON psc.evidence_share FOR EACH ROW"
              + " EXECUTE FUNCTION psc.test_refuses()");
      EvidenceFlow.readable(
          intake,
          w.world.tenant.id(),
          UUID.fromString(replaced.path("uploadId").asString()),
          LinkedWorld.CLEANED);
    } finally {
      Fixtures.exec("DROP FUNCTION psc.test_refuses() CASCADE");
    }
    assertThat(
            Fixtures.text(
                "SELECT current_version_no::text FROM psc.evidence_record WHERE id = ?", evidence))
        .isEqualTo("2");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'offerEvidence'"
                    + " AND outcome = 'failure' AND subject_id = ?",
                evidence.toString()))
        .isEqualTo(1);
  }
}
