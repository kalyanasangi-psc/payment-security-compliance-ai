package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Running permitted security tests, stopping them, and what their results are worth (M7, ADR-0012,
 * ADR-0022). The testing service is played by the test; nothing is tested here.
 */
class SecurityTestRunTest extends SecurityTestFlow {

  private static final String WEB = "SDS-T-WEB";
  private static final String REQ = "SDS-2.3";
  private static final String CLEAN = "{\"format\":\"psc-security-test-1\",\"findings\":[]}";
  private static final String WEAK =
      "{\"format\":\"psc-security-test-1\",\"findings\":["
          + "{\"rule\":\"10038\",\"severity\":\"medium\",\"title\":\"No content policy\"},"
          + "{\"rule\":\"10020\",\"severity\":\"medium\",\"title\":\"May be framed\"},"
          + "{\"rule\":\"10021\",\"severity\":\"low\",\"title\":\"No sniffing rule\"}]}";

  Caller tester;

  @Override
  AssessmentWorld newWorld() throws Exception {
    return new AssessmentWorld(port, artifacts, "sds-1", UnaryOperator.identity());
  }

  @BeforeEach
  void emptyQueue() {
    Fixtures.exec(
        "UPDATE psc.security_test_job SET status = 'failed', error = 'test_over',"
            + " finished_at = now() WHERE status IN ('queued', 'running', 'checking')");
    tester = new Caller(CA.client(TESTER));
  }

  // ---------- Steps ----------

  /** A permitted plan with both tests of the pack. */
  private JsonNode permitted() {
    named(security);
    JsonNode plan =
        status(
            create(
                world.manager,
                Passkey.json()
                    .writeValueAsString(
                        body(
                            "tests",
                            List.of(
                                Map.of("testId", "SDS-T-TLS", "profileId", "tls-default"),
                                Map.of("testId", WEB, "profileId", "web-baseline")),
                            "targets",
                            List.of(TARGET),
                            "window",
                            Map.of("notBefore", in(-1), "notAfter", in(7)),
                            "limits",
                            Map.of("requestsPerSecond", 5, "maxRequests", 500, "maxMinutes", 10)))),
            201);
    prove(plan);
    ok(decide(world.manager2, signed(plan), "approve"));
    return plan(world.manager, plan);
  }

  private static HttpResponse<String> start(Actor by, JsonNode plan, String test) {
    return by.browser()
        .post(
            "/api/v1/test-plans/" + plan.path("testPlanId").asString() + "/jobs",
            "{\"testId\":\"" + test + "\"}");
  }

  private static JsonNode started(Actor by, JsonNode plan, String test) {
    JsonNode job = status(start(by, plan, test), 201);
    OpenApiSchemas.assertValid("TestJob", job);
    assertThat(job.path("status").asString()).isEqualTo("queued");
    return job;
  }

  private static JsonNode latest(Actor by, JsonNode plan) {
    JsonNode jobs =
        ok(by.browser().get("/api/v1/test-plans/" + plan.path("testPlanId").asString() + "/jobs"));
    OpenApiSchemas.assertValid("TestJob", jobs.get(0));
    return jobs.get(0);
  }

  private static void ended(JsonNode job, String status, String error) {
    assertThat(job.path("status").asString() + " " + job.path("error").asString())
        .isEqualTo(status + " " + error);
  }

  private JsonNode claim() throws Exception {
    return status(tester.post("/internal/test-jobs/claim", "{}"), 200);
  }

  private HttpResponse<String> post(JsonNode job, String step, Map<String, Object> body)
      throws Exception {
    body.put("lease", job.path("lease").asString());
    return tester.post(
        "/internal/test-jobs/" + job.path("jobId").asString() + "/" + step,
        Passkey.json().writeValueAsString(body));
  }

  private HttpResponse<String> result(JsonNode job, String content) throws Exception {
    return post(
        job,
        "result",
        body(
            "sha256",
            EvidenceFlow.sha256(content),
            "sizeBytes",
            content.length(),
            "requests",
            12,
            "toolVersion",
            "2.17.1"));
  }

  private static JsonNode claims(JsonNode job) {
    return Json.read(part(job.path("job").asString(), 1));
  }

  private static String part(String jws, int index) {
    return new String(
        Base64.getUrlDecoder().decode(jws.split("\\.")[index]), StandardCharsets.UTF_8);
  }

  private JsonNode withdrawn() throws Exception {
    String list =
        status(tester.post("/internal/test-jobs/withdrawn", "{}"), 200).path("list").asString();
    assertThat(Json.read(part(list, 0)).path("typ").asString())
        .isEqualTo("psc-test-withdrawals+jws");
    return Json.read(part(list, 1));
  }

  private static UUID uploadOf(JsonNode job) {
    return Fixtures.uuid(
        "SELECT id FROM psc.evidence_upload WHERE test_job_id = ?::uuid",
        job.path("jobId").asString());
  }

  /** The pipeline's reports for a file with this content. */
  private UUID checked(UUID upload, String content) throws Exception {
    String hash = EvidenceFlow.sha256(content);
    intake.received(upload, hash, content.length());
    intake.scanned(upload, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
    intake.parsed(upload, "parser-1.0.0", EvidenceFlow.intermediate(upload), hash);
    EvidenceIntake.Cleaned c = EvidenceFlow.cleaned(world.tenant.id(), upload);
    Path file = CLEANED_FILES.resolve(c.objectKey());
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
    return intake
        .accepted(
            upload,
            new EvidenceIntake.Cleaned(
                c.objectKey(),
                EvidenceFlow.sha256(content),
                c.classification(),
                c.dlpOutcome(),
                c.rulesetVersion(),
                c.redactionCount(),
                c.categories(),
                c.transformations(),
                hash,
                c.inputSha256(),
                content.startsWith("{") ? List.of(scan(content)) : List.of()))
        .evidenceId();
  }

  /** What the parser makes of the file (evidence-collection, scans.py). */
  private static EvidenceIntake.ScanReport scan(String content) {
    List<EvidenceIntake.ScanFinding> items = new ArrayList<>();
    Json.read(content)
        .path("findings")
        .forEach(f ->
            items.add(
                new EvidenceIntake.ScanFinding(
                    f.path("rule").asString(),
                    f.path("title").asString(),
                    f.path("severity").asString(),
                    null,
                    null,
                    null,
                    "/",
                    null)));
    return new EvidenceIntake.ScanReport(
        "security_test", "zap", "2.17.1", TARGET, null, true, null, items.size(), 0, items);
  }

  /** What the platform itself counts in the result. */
  private JsonNode counted() {
    return ok(world
            .assessor
            .browser()
            .get(
                "/api/v1/assessments/"
                    + assessment
                    + "/requirements/"
                    + REQ
                    + "/collected-answers"))
        .path("items");
  }

  private UUID tested(JsonNode plan, String content) throws Exception {
    started(world.manager, plan, WEB);
    JsonNode job = claim();
    status(result(job, content), 200);
    return checked(uploadOf(job), content);
  }

  private static HttpResponse<String> read(Actor by, UUID evidence, int version, int serious) {
    return read(by, evidence, version, serious, "test");
  }

  private static HttpResponse<String> read(
      Actor by, UUID evidence, int version, int serious, String way) {
    return by.browser()
        .post(
            "/api/v1/evidence/records/" + evidence + "/readings",
            json(
                body(
                    "evidenceVersion", version,
                    "definitionId", "SDS-EV-WEBTEST",
                    "evidenceDate", LocalDate.now(ZoneOffset.UTC).toString(),
                    "procedureTypes", List.of(way),
                    "answers", Map.of("serious_weaknesses", serious))));
  }

  private HttpResponse<String> conclude(String value, UUID evidence) {
    return world
        .assessor
        .browser()
        .post(
            "/api/v1/assessments/" + assessment + "/requirements/" + REQ + "/proposals",
            json(
                body(
                    "dimension",
                    "finding",
                    "proposedValue",
                    value,
                    "rationale",
                    "As the result of the website test says.",
                    "evidenceIds",
                    List.of(evidence))),
            Map.of(
                "If-Match", requirement(world.assessor, assessment, REQ).path("etag").asString()));
  }

  private static String json(Object value) {
    return Passkey.json().writeValueAsString(value);
  }

  private void applies() {
    ok(propose(world.manager, assessment, REQ, "applicability", "applicable", "In scope"));
  }

  // ---------- The way through ----------

  @Test
  void aPermittedTestRunsAndItsResultIsEvidenceThatSomebodyElseJudges() throws Exception {
    applies();
    JsonNode plan = permitted();
    assertThat(claim().path("jobId").isNull()).isTrue();
    JsonNode job = started(world.manager, plan, WEB);
    assertThat(testing(REQ)).isEqualTo("running");
    // One test of a plan at a time.
    assertThat(code(start(world.manager2, plan, "SDS-T-TLS"), 409)).isEqualTo("TEST_RUNNING");

    JsonNode claimed = claim();
    assertThat(claimed.path("jobId").asString()).isEqualTo(job.path("jobId").asString());
    JsonNode header = Json.read(part(claimed.path("job").asString(), 0));
    assertThat(header.path("alg").asString()).isEqualTo("ES256");
    assertThat(header.path("typ").asString()).isEqualTo("psc-test-job+jws");
    assertThat(header.size()).isEqualTo(3);
    JsonNode claims = claims(claimed);
    assertThat(claims.path("jti").asString()).isEqualTo(job.path("jobId").asString());
    assertThat(claims.path("planDigest").asString()).isEqualTo(plan.path("planDigest").asString());
    assertThat(claims.path("targets").get(0).path("host").asString())
        .isEqualTo("practice.psc.test");
    assertThat(claims.path("targets").get(0).path("ports").toString()).isEqualTo("[8443]");
    assertThat(claims.path("imageDigest").asString()).startsWith("ghcr.io/zaproxy/zaproxy@sha256:");
    assertThat(claims.path("intrusive").asBoolean(true)).isFalse();
    assertThat(claims.path("maxRuntimeSec").asInt()).isEqualTo(600);
    assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isBetween(600L, 720L);
    assertThat(claim().path("jobId").isNull()).isTrue();
    status(post(claimed, "alive", body()), 200);

    JsonNode fields = status(result(claimed, CLEAN), 200).path("fields");
    assertThat(fields.isEmpty()).isFalse();
    assertThat(testing(REQ)).isEqualTo("pending_results");
    // A repeated report gives the same form again; another result does not get in.
    status(result(claimed, CLEAN), 200);
    assertThat(code(result(claimed, "something else"), 409)).isEqualTo("JOB_ENDED");
    UUID evidence = checked(uploadOf(claimed), CLEAN);

    JsonNode done = latest(world.assessor, plan);
    assertThat(done.path("status").asString()).isEqualTo("completed");
    assertThat(done.path("evidenceId").asString()).isEqualTo(evidence.toString());
    assertThat(done.path("requests").asInt()).isEqualTo(12);
    assertThat(done.path("mayCancel").asBoolean()).isFalse();
    assertThat(testing(REQ)).isEqualTo("completed");
    assertThat(testing("SDS-1.1")).isEqualTo("authorized");
    JsonNode provenance =
        Json.read(
            Fixtures.text(
                "SELECT provenance::text FROM psc.evidence_version WHERE evidence_id = ?",
                evidence));
    assertThat(provenance.toString()).contains("security_test", TARGET, "psc-testing-service");
    assertThat(
            Fixtures.text(
                "SELECT trust_level || ' ' || collection_method FROM psc.evidence_version"
                    + " WHERE evidence_id = ?",
                evidence))
        .isEqualTo("T3_automated_scanner automatic");

    // Whoever wrote the plan and started the test does not say what it shows.
    assertThat(code(read(world.manager, evidence, 1, 0), 403)).isNotBlank();
    assertThat(code(read(world.assessor, evidence, 1, 0, "document_review"), 400))
        .isEqualTo("INVALID_READING");
    status(read(world.assessor, evidence, 1, 0), 201);
    ok(conclude("satisfied", evidence));
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action IN"
                    + " ('startSecurityTest', 'securityTestHanded', 'securityTestDelivered')",
                world.tenant.id()))
        .isEqualTo(3);
  }

  @Test
  void whoeverWroteThePlanDoesNotJudgeTheResultEvenIfSomebodyElseStartedIt() throws Exception {
    applies();
    started(world.manager2, permitted(), WEB);
    JsonNode job = claim();
    status(result(job, CLEAN), 200);
    UUID evidence = checked(uploadOf(job), CLEAN);
    assertThat(code(read(world.manager, evidence, 1, 0), 403)).isNotBlank();
    status(read(world.assessor, evidence, 1, 0), 201);
    // Core asked first; the database does not take it from them either.
    String columns =
        "tenant_id, evidence_version_id, version_id, definition_id, fact_key, requirement_ids,"
            + " answers, procedure_types, evidence_date";
    assertThat(
            refusal(
                world.manager,
                "INSERT INTO psc.evidence_reading (id, recorded_by, "
                    + columns
                    + ") SELECT gen_random_uuid(), '"
                    + world.manager.userId()
                    + "', "
                    + columns
                    + " FROM psc.evidence_reading WHERE evidence_version_id = (SELECT id FROM"
                    + " psc.evidence_version WHERE evidence_id = '"
                    + evidence
                    + "')"))
        .contains("psc:evidence_reading_own");
  }

  @Test
  void aRequirementIsNotSatisfiedBeforeItsTestIsDone() throws Exception {
    applies();
    JsonNode plan = permitted();
    UUID evidence = tested(plan, CLEAN);
    status(read(world.assessor, evidence, 1, 0), 201);
    // The test is marked as blocked after it ran: the run says nothing about the time after that.
    ok(block(world.manager, WEB, BLOCK));
    assertThat(testing(REQ)).isEqualTo("blocked");
    assertThat(problems(conclude("satisfied", evidence))).contains("GUARDRAIL_G14_BLOCKED_TEST");
    ok(block(world.manager, WEB, "{\"blocked\":false}"));
    assertThat(testing(REQ)).isEqualTo("awaiting_authorization");
    assertThat(problems(conclude("satisfied", evidence))).contains("GUARDRAIL_G14_TEST_NOT_DONE");
  }

  // ---------- Repairs ----------

  @Test
  void aRepairIsAcceptedOnlyWithATestThatWasDoneAfterIt() throws Exception {
    applies();
    JsonNode plan = permitted();
    UUID evidence = tested(plan, WEAK);
    // The platform counts itself; whoever confirms sees if somebody records something else.
    JsonNode counted = counted();
    assertThat(counted.size()).isEqualTo(1);
    assertThat(counted.get(0).path("provider").asString()).isEqualTo("security_test");
    assertThat(counted.get(0).path("answers").path("serious_weaknesses").asInt(-1)).isEqualTo(2);
    status(read(world.assessor, evidence, 1, 0), 201);
    assertThat(
            Fixtures.text(
                "SELECT (collected_answers ->> 'serious_weaknesses') || ' ' || (answers ->>"
                    + " 'serious_weaknesses') FROM psc.evidence_reading r JOIN"
                    + " psc.evidence_version v ON v.id = r.evidence_version_id WHERE"
                    + " v.evidence_id = ?",
                evidence))
        .isEqualTo("2 0");
    status(read(world.assessor, evidence, 1, 2), 201);
    ok(conclude("not_satisfied", evidence));
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessment);
    Actor fixer = world.actor("evidence_contributor");
    JsonNode measure =
        status(
            world
                .manager
                .browser()
                .post(
                    "/api/v1/findings/" + version + ":" + REQ + "/remediations",
                    json(
                        body(
                            "recommendation",
                            "Set the missing security headers.",
                            "securityImpact",
                            "Pages can be shown inside other websites.",
                            "priority",
                            "high",
                            "affectedComponents",
                            List.of("website"),
                            "ownerUserId",
                            fixer.userId(),
                            "dueDate",
                            LocalDate.now(ZoneOffset.UTC).plusDays(10).toString(),
                            "retestRequired",
                            true))),
            201);
    String id = measure.path("remediationId").asString();
    JsonNode again = detail(id).path("testsAgain").get(0);
    assertThat(again.path("testId").asString()).isEqualTo(WEB);
    assertThat(again.path("done").asBoolean()).isFalse();
    assertThat(again.path("testPlanId").asString()).isEqualTo(plan.path("testPlanId").asString());

    // A file that somebody uploads is no test.
    UUID upload = EvidenceFlow.upload(world.owner, assessment, REQ);
    UUID paper =
        EvidenceFlow.readable(intake, world.tenant.id(), upload, "We repaired the website.");
    assertThat(code(read(world.assessor, paper, 1, 0), 409)).isEqualTo("SOURCE_NOT_ACCEPTED");
    String review = report(id, paper);
    assertThat(proofState(review)).contains("tests_again", "tests_missing");
    assertThat(problems(decide(world.assessor2, review, "approve")))
        .contains("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    ok(decide(world.assessor2, review, "reject"));

    // Tested again, but the report leaves its result out: still no.
    UUID second = tested(plan, CLEAN + " ");
    assertThat(second).isEqualTo(evidence);
    assertThat(detail(id).path("testsAgain").get(0).path("done").asBoolean()).isTrue();
    status(read(world.assessor, second, 2, 0), 201);
    review = report(id, paper);
    assertThat(problems(decide(world.assessor2, review, "approve")))
        .contains("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    ok(decide(world.assessor2, review, "reject"));

    // A run that began only after the report does not show what was reported.
    review = report(id, second);
    assertThat(proofState(review)).contains("tests_done");
    withoutTriggers(
        "UPDATE psc.remediation_event SET created_at = created_at - interval '1 hour'"
            + " WHERE kind = 'submitted' AND changes ->> 'reviewId' = '"
            + review
            + "'");
    assertThat(problems(decide(world.assessor2, review, "approve")))
        .contains("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
    ok(decide(world.assessor2, review, "reject"));

    // Whoever repairs it sees that the test was done again, but no other files of colleagues.
    JsonNode theirs = ok(fixer.browser().get("/api/v1/remediations/" + id)).path("proof");
    assertThat(theirs.size()).isEqualTo(1);
    assertThat(theirs.get(0).path("evidenceId").asString()).isEqualTo(second.toString());
    review = report(fixer, id, second);
    assertThat(proofState(review)).contains("tests_done");
    ok(decide(world.assessor2, review, "approve"));
    assertThat(detail(id).path("remediation").path("status").asString()).isEqualTo("closed");
  }

  private JsonNode detail(String id) {
    JsonNode detail = ok(world.owner.browser().get("/api/v1/remediations/" + id));
    OpenApiSchemas.assertValid("RemediationDetail", detail);
    return detail;
  }

  private String proofState(String review) {
    return ok(world.assessor.browser().get("/api/v1/reviews/" + review)).toString();
  }

  private String report(String id, UUID proof) {
    return report(world.manager, id, proof);
  }

  private String report(Actor by, String id, UUID proof) {
    return status(
            by.browser()
                .post(
                    "/api/v1/remediations/" + id + "/closure",
                    json(Map.of("closureEvidenceIds", List.of(proof), "comment", "Repaired.")),
                    Map.of("If-Match", detail(id).path("remediation").path("etag").asString())),
            202)
        .path("reviewId")
        .asString();
  }

  // ---------- Stopping ----------

  @Test
  void whateverEndsThePermissionStopsTheTestAndItHandsInNothing() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode running = claim();
    assertThat(withdrawn().path("jobs").toString())
        .doesNotContain(running.path("jobId").asString());
    ok(revoke(world.owner, plan));
    ended(latest(world.manager, plan), "cancelled", "permission_ended");
    assertThat(withdrawn().path("jobs").toString()).contains(running.path("jobId").asString());
    assertThat(code(result(running, CLEAN), 404)).isEqualTo("UNKNOWN_JOB");
    assertThat(code(post(running, "alive", body()), 404)).isEqualTo("UNKNOWN_JOB");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_upload WHERE test_job_id = ?::uuid",
                running.path("jobId").asString()))
        .isZero();
    assertThat(code(start(world.manager, plan, WEB), 409)).isEqualTo("TEST_NOT_PERMITTED");
  }

  @Test
  void everybodyWhoSeesTheTestsCanCancelOneAndAManagerStopsAll() throws Exception {
    JsonNode plan = permitted();
    JsonNode job = started(world.manager, plan, WEB);
    String cancel = "/api/v1/test-jobs/" + job.path("jobId").asString() + "/cancel";
    Actor auditor = world.actor("readonly_auditor");
    assertThat(latest(auditor, plan).path("mayCancel").asBoolean()).isFalse();
    assertThat(auditor.browser().post(cancel, "{}").statusCode()).isEqualTo(403);
    JsonNode cancelled = ok(world.owner.browser().post(cancel, "{}"));
    OpenApiSchemas.assertValid("TestJob", cancelled);
    ended(cancelled, "cancelled", "cancelled");
    assertThat(code(world.owner.browser().post(cancel, "{}"), 409)).isEqualTo("TEST_OVER");
    assertThat(claim().path("jobId").isNull()).isTrue();
    // The permission stays; the test can start again.
    assertThat(testing(REQ)).isEqualTo("authorized");

    started(world.manager, plan, WEB);
    JsonNode running = claim();
    ok(
        world
            .manager2
            .browser()
            .post("/api/v1/testing/emergency-stop", "{\"reason\":\"Something is off\"}"));
    ended(latest(world.manager, plan), "cancelled", "permission_ended");
    assertThat(withdrawn().path("jobs").toString()).contains(running.path("jobId").asString());
  }

  @Test
  void aServiceThatDisappearsLosesItsJob() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode running = claim();
    Fixtures.exec(
        "UPDATE psc.security_test_job SET lease_until = now() - interval '1 second'"
            + " WHERE id = ?::uuid",
        running.path("jobId").asString());
    assertThat(code(result(running, CLEAN), 404)).isEqualTo("UNKNOWN_JOB");
    Fixtures.count("SELECT psc.expire_test_jobs(10)");
    ended(latest(world.manager, plan), "failed", "service_lost");
    assertThat(withdrawn().path("jobs").toString()).contains(running.path("jobId").asString());
  }

  // ---------- What is looked at again ----------

  @Test
  void theProofIsLookedUpAgainRightBeforeTheTest() throws Exception {
    JsonNode plan = permitted();
    PRACTICE_SITE.clear();
    started(world.manager, plan, WEB);
    assertThat(claim().path("jobId").isNull()).isTrue();
    ended(latest(world.manager, plan), "blocked", "proof_missing");
    // Not done and not counted as done.
    assertThat(testing(REQ)).isEqualTo("authorized");
  }

  @Test
  void whatChangedSinceTheStartStopsTheTest() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    Fixtures.exec(
        "UPDATE psc.membership SET roles = '{readonly_auditor}' WHERE tenant_id = ? AND user_id = ?",
        world.tenant.id(),
        world.manager.userId());
    assertThat(claim().path("jobId").isNull()).isTrue();
    ended(latest(world.manager2, plan), "failed", "access_ended");

    started(world.manager2, plan, WEB);
    JsonNode running = claim();
    assertThat(running.path("jobId").isNull()).isFalse();
    Fixtures.exec(
        "UPDATE psc.membership SET roles = '{readonly_auditor}' WHERE tenant_id = ? AND user_id = ?",
        world.tenant.id(),
        world.manager2.userId());
    // The service hears it with its next sign of life, and the list names the job.
    assertThat(status(post(running, "alive", body()), 200).path("ended").asBoolean()).isTrue();
    assertThat(withdrawn().path("jobs").toString()).contains(running.path("jobId").asString());
    assertThat(result(running, CLEAN).statusCode()).isEqualTo(404);
    ended(latest(world.assessor, plan), "failed", "access_ended");
  }

  @Test
  void theEndOfASignatoryEndsWhatTheySignedAndTheTestThatRuns() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode running = claim();
    status(post(running, "alive", body()), 200);
    ok(name(world.admin, security, "reject"));
    ended(latest(world.manager, plan), "cancelled", "permission_ended");
    assertThat(withdrawn().path("jobs").toString()).contains(running.path("jobId").asString());
    assertThat(plan(world.manager, plan).path("authorization").path("state").asString())
        .isEqualTo("revoked");
    // Named again, the old signature permits nothing.
    named(security);
    assertThat(start(world.manager, plan, WEB).statusCode()).isEqualTo(409);
  }

  @Test
  void aTestIsDoneOnlyForTheRequirementsWhoseEvidenceItsResultIs() throws Exception {
    applies();
    JsonNode plan = permitted();
    tested(plan, CLEAN);
    assertThat(testing(REQ)).isEqualTo("completed");
    // As if the requirement had not applied when the test ran.
    withoutTriggers(
        "DELETE FROM psc.evidence_mapping WHERE requirement_id = '"
            + REQ
            + "' AND tenant_id = '"
            + world.tenant.id()
            + "'");
    ok(block(world.manager, "SDS-T-TLS", BLOCK)); // whatever makes Core look again
    assertThat(testing(REQ)).isEqualTo("awaiting_authorization");
  }

  private static void withoutTriggers(String sql) throws Exception {
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(sql);
    }
  }

  @Test
  void aTestThatCannotBeDoneIsBlockedAndAFailedOneCanRunAgain() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    status(post(claim(), "failed", body("reason", "isolation_mismatch")), 200);
    ended(latest(world.manager, plan), "blocked", "isolation_mismatch");
    started(world.manager, plan, WEB);
    JsonNode job = claim();
    assertThat(post(job, "failed", body("reason", "whatever i want")).statusCode()).isEqualTo(400);
    status(post(job, "failed", body("reason", "time_over")), 200);
    ended(latest(world.manager, plan), "failed", "time_over");
    assertThat(testing(REQ)).isEqualTo("authorized");
  }

  // ---------- Results ----------

  @Test
  void onlyTheAnnouncedFileBecomesEvidence() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode job = claim();
    status(result(job, CLEAN), 200);
    UUID upload = uploadOf(job);
    assertThatThrownBy(() -> checked(upload, "another file")).hasMessageContaining("MISMATCH");
    assertThat(testing(REQ)).isEqualTo("pending_results");
    intake.failed(upload, EvidenceIntake.RejectionStage.DLP, "internal_error", false);
    ended(latest(world.manager, plan), "failed", "internal_error");
    assertThat(testing(REQ)).isEqualTo("authorized");
  }

  @Test
  void aResultWithMalwareEndsItsTest() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode job = claim();
    status(result(job, CLEAN), 200);
    UUID upload = uploadOf(job);
    intake.received(upload, EvidenceFlow.sha256(CLEAN), CLEAN.length());
    assertThat(testing(REQ)).isEqualTo("pending_results");
    intake.scanned(upload, "scanner-1.0.0", EvidenceIntake.Verdict.REJECTED, "malware_detected");
    assertThat(latest(world.manager, plan).path("status").asString()).isEqualTo("failed");
    assertThat(testing(REQ)).isEqualTo("authorized");
  }

  @Test
  void aResultHasALimitAndAForm() throws Exception {
    JsonNode plan = permitted();
    started(world.manager, plan, WEB);
    JsonNode job = claim();
    String sha = EvidenceFlow.sha256("x");
    for (Map<String, Object> wrong :
        List.of(
            body("sha256", sha, "sizeBytes", 2_000_000, "requests", 1, "toolVersion", "1"),
            body("sha256", "x", "sizeBytes", 10, "requests", 1, "toolVersion", "1"),
            body("sha256", sha, "sizeBytes", 10, "requests", -1, "toolVersion", "1"),
            body("sha256", sha, "sizeBytes", 10, "requests", 1, "toolVersion", "a b\n"))) {
      assertThat(post(job, "result", wrong).statusCode()).as(wrong.toString()).isEqualTo(400);
    }
    JsonNode other = Json.read("{\"jobId\":\"" + UUID.randomUUID() + "\",\"lease\":\"x\"}");
    assertThat(result(other, CLEAN).statusCode()).isEqualTo(400);
  }

  // ---------- Who ----------

  @Test
  void rolesProductsCompaniesAndServicesAreKeptApart() throws Exception {
    JsonNode plan = permitted();
    for (Actor reader : List.of(world.owner, world.assessor, world.admin)) {
      assertThat(start(reader, plan, WEB).statusCode()).isEqualTo(403);
    }
    assertThat(code(start(world.manager, plan, "SDS-T-ELSE"), 409)).isEqualTo("TEST_NOT_PLANNED");
    JsonNode job = started(security, plan, WEB);
    AssessmentWorld other = newWorld();
    String jobs = "/api/v1/test-plans/" + plan.path("testPlanId").asString() + "/jobs";
    String cancel = "/api/v1/test-jobs/" + job.path("jobId").asString() + "/cancel";
    assertThat(start(other.manager, plan, WEB).statusCode()).isEqualTo(404);
    assertThat(other.manager.browser().get(jobs).statusCode()).isEqualTo(404);
    assertThat(other.manager.browser().post(cancel, "{}").statusCode()).isEqualTo(404);
    for (String subject : List.of(SCANNER, PARSER, DLP, SWEEPER, COLLECTOR)) {
      Caller caller = new Caller(CA.client(subject));
      assertThat(caller.post("/internal/test-jobs/claim", "{}").statusCode())
          .as(subject)
          .isEqualTo(403);
    }
    assertThat(tester.post("/internal/collections/claim", "{}").statusCode()).isEqualTo(403);
    JsonNode claimed = claim();
    // Without the lease the number of the job says nothing.
    String wrongLease = "{\"lease\":\"" + UUID.randomUUID() + "\"}";
    assertThat(
            tester
                .post(
                    "/internal/test-jobs/" + claimed.path("jobId").asString() + "/alive",
                    wrongLease)
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void onlySoManyTestsRunInAnHour() throws Exception {
    JsonNode plan = permitted();
    for (int i = 0; i < 20; i++) {
      JsonNode job = started(world.manager, plan, WEB);
      ok(
          world
              .manager
              .browser()
              .post("/api/v1/test-jobs/" + job.path("jobId").asString() + "/cancel", "{}"));
    }
    assertThat(code(start(world.manager, plan, WEB), 429)).isEqualTo("TOO_MANY_TESTS");
  }

  // ---------- The database itself ----------

  private String job(JsonNode plan, String test, String tool, String profile, String target) {
    return "INSERT INTO psc.security_test_job (id, tenant_id, plan_id, version_id,"
        + " authorization_id, test_id, requirement_ids, tool_id, profile_id, target, requested_by)"
        + " SELECT gen_random_uuid(), p.tenant_id, p.id, p.version_id, '"
        + plan.path("authorization").path("authorizationId").asString()
        + "', '"
        + test
        + "', ARRAY['SDS-2.3'], '"
        + tool
        + "', '"
        + profile
        + "', '"
        + target
        + "', '"
        + world.manager.userId()
        + "' FROM psc.security_test_plan p WHERE p.id = '"
        + plan.path("testPlanId").asString()
        + "'";
  }

  /** The test service refuses a result of any version but the one in the signed order. */
  @Test
  void theCatalogueNamesTheVersionOfOurWebCheck() throws Exception {
    String program =
        Files.readString(Path.of("../security-testing/src/psc_testing/inside/web_check.py"));
    assertThat(program)
        .contains(
            "VERSION = \""
                + Fixtures.text(
                    "SELECT version FROM psc.security_tool WHERE tool_id = 'psc-web-check'")
                + "\"");
  }

  @Test
  void theDatabaseRefusesATestThatNobodyPermitted() throws Exception {
    JsonNode plan = permitted();
    assertThat(refusal(world.manager, job(plan, WEB, "zap", "web-baseline", TARGET))).isNull();
    for (String wrong :
        List.of(
            job(plan, WEB, "zap", "web-baseline", "https://other.example:443"),
            job(plan, WEB, "psc-web-check", "web-baseline", TARGET),
            job(plan, WEB, "zap", "tls-default", TARGET),
            job(plan, "SDS-T-ELSE", "zap", "web-baseline", TARGET))) {
      assertThat(refusal(world.manager, wrong)).contains("psc:test_job_invalid");
    }
    // In somebody else's name.
    assertThat(refusal(world.manager2, job(plan, WEB, "zap", "web-baseline", TARGET)))
        .contains("psc:test_job_invalid");
    JsonNode started = started(world.manager, plan, WEB);
    String id = started.path("jobId").asString();
    for (String wrong :
        List.of(
            "UPDATE psc.security_test_job SET status = 'completed' WHERE id = '" + id + "'",
            "UPDATE psc.security_test_job SET target = 'https://x' WHERE id = '" + id + "'",
            "UPDATE psc.security_test_job SET lease = gen_random_uuid() WHERE id = '" + id + "'",
            "DELETE FROM psc.security_test_job WHERE id = '" + id + "'")) {
      assertThat(refusal(world.manager, wrong)).as(wrong).isNotNull();
    }
    ok(revoke(world.owner, plan));
    assertThat(refusal(world.manager, job(plan, WEB, "zap", "web-baseline", TARGET)))
        .contains("psc:test_job_invalid");
  }
}
