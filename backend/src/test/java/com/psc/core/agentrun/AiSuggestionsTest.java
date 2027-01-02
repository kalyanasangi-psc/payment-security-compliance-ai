package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * What the AI may read and suggest (V30, ADR-0018 amendment): evidence text without file names,
 * quotes Core looks up itself, and suggestions that count for nothing until a person takes them
 * over. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AiSuggestionsTest extends ToolListenerIntegrationTest {

  private static final String REQ = "SDS-1.2";
  private static final String KEYREV = "SDS-EV-KEYREV";
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
  private static final String QUOTE = "All demo keys were reviewed";
  private static final String TEXT =
      "{\"format\":\"zip\",\"units\":["
          + "{\"name\":\"secret-customer-name.txt\",\"format\":\"text\",\"content\":"
          + "\"Key review of December.\\nAll demo keys\\nwere reviewed.\"},"
          + "{\"name\":\"other-customer.txt\",\"format\":\"text\",\"content\":\"Nothing else.\"}]}";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private EvidenceIntake intake;

  private AssessmentWorld world;
  private ToolClient ai;
  private String assessment;
  private UUID evidence;
  private StartedRun run;

  @BeforeAll
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-agent-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @BeforeEach
  void aRunOverReadableEvidence() {
    assessment = world.createAssessment(world.manager);
    ok(propose(world.assessor, assessment, REQ, "applicability", "applicable", "In scope"));
    evidence =
        AgentEvidence.readable(intake, world.tenant.id(), world.owner, assessment, TEXT, REQ);
    run = AgentToolSupport.start(runtime, world.manager, assessment, "validation_gaps", null);
  }

  @AfterEach
  void endTheRun() {
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
  }

  // ---------- Steps ----------

  private HttpResponse<String> call(String tool, Object body) {
    return call(tool, UUID.randomUUID().toString(), body);
  }

  private HttpResponse<String> call(String tool, String key, Object body) {
    return ai.call(tool, run.token(), run.threadId(), key, json(body));
  }

  private JsonNode data(String tool, Object body) {
    HttpResponse<String> response = call(tool, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode data = Json.read(response.body()).path("data");
    AgentToolSupport.assertOutput(tool, data);
    return data;
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  private Map<String, Object> answers(boolean performed, String quote) {
    return map(
        "requirementId",
        REQ,
        "evidenceId",
        evidence.toString(),
        "evidenceVersion",
        1,
        "definitionId",
        KEYREV,
        "answers",
        List.of(map("fact", "performed", "value", performed, "quote", quote)));
  }

  private String suggested(boolean performed) {
    return data("save_answer_suggestion", answers(performed, QUOTE))
        .path("suggestionId")
        .asString();
  }

  /** What the AI says it was given. */
  private List<Map<String, Object>> read(int version) {
    return List.of(map("evidenceId", evidence.toString(), "evidenceVersion", version));
  }

  private Map<String, Object> notSatisfied() {
    return map(
        "requirementId",
        REQ,
        "proposedStatus",
        "not_satisfied",
        "rationale",
        "The review is not dated",
        "citations",
        List.of(
            map("kind", "catalogue", "ref", REQ),
            map("kind", "evidence", "ref", evidence.toString())),
        "procedures",
        AgentToolSupport.procedures(REQ, "not_met", evidence),
        "quotes",
        List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)),
        "evidenceRead",
        read(1));
  }

  private Map<String, Object> measure() {
    return map(
        "requirementId",
        REQ,
        "recommendation",
        "Review all keys once a year and record it.",
        "securityImpact",
        "Old keys may stay in use.",
        "priority",
        "high");
  }

  private JsonNode results(Actor by) {
    JsonNode list =
        ok(
            by.browser()
                .get("/api/v1/assessments/" + assessment + "/requirements/" + REQ + "/ai-results"));
    OpenApiSchemas.assertValid("AiResultList", list);
    return list.path("items");
  }

  private HttpResponse<String> takeOver(Actor by, String suggestionId, boolean performed) {
    return by.browser()
        .post(
            "/api/v1/evidence/records/" + evidence + "/readings",
            json(
                map(
                    "evidenceVersion",
                    1,
                    "definitionId",
                    KEYREV,
                    "evidenceDate",
                    TODAY.toString(),
                    "procedureTypes",
                    List.of("document_review"),
                    "answers",
                    Map.of("performed", performed),
                    "suggestionId",
                    suggestionId)));
  }

  private static HttpResponse<String> reject(Actor by, String suggestionId) {
    return by.browser().post("/api/v1/ai-suggestions/" + suggestionId + "/reject", "{}");
  }

  private static String status(String suggestionId) {
    return Fixtures.text("SELECT status FROM psc.ai_suggestion WHERE id = ?::uuid", suggestionId);
  }

  private long readings() {
    return Fixtures.count(
        "SELECT count(*) FROM psc.evidence_reading r JOIN psc.evidence_version v"
            + " ON v.id = r.evidence_version_id WHERE v.evidence_id = ?",
        evidence);
  }

  // ---------- Reading ----------

  @Test
  void theAiReadsTextAndQuestionsButNoFileNames() {
    JsonNode asked = data("get_requirement", map("packId", world.packId, "requirementId", REQ));
    assertThat(asked.path("text").asString()).isNotBlank();
    assertThat(asked.path("evidenceDefinitions")).hasSize(1);
    JsonNode definition = asked.path("evidenceDefinitions").get(0);
    assertThat(definition.path("definitionId").asString()).isEqualTo(KEYREV);
    assertThat(definition.path("questions").get(0).path("fact").asString()).isEqualTo("performed");

    JsonNode without = data("get_evidence", map("evidenceId", evidence.toString()));
    assertThat(without.path("content").path("excerpts")).isEmpty();
    JsonNode read = data("get_evidence", map("evidenceId", evidence.toString(), "page", 1));
    JsonNode page = read.path("content").path("excerpts").get(0);
    assertThat(page.path("pages").asInt()).isEqualTo(1);
    assertThat(page.path("text").asString())
        .contains("All demo keys\nwere reviewed.", "Nothing else.")
        .doesNotContain("customer");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'agentToolCall'"
                    + " AND subject_id = ? AND details ->> 'tool' = 'get_evidence'"
                    + " AND details ->> 'page' = '1'",
                run.runId().toString()))
        .isEqualTo(1);
    assertThat(call("get_evidence", map("evidenceId", evidence.toString(), "page", 2)).statusCode())
        .isEqualTo(404);
  }

  @Test
  void aChangedFileAndAPageThatIsTooLargeAreNotRead() throws Exception {
    java.nio.file.Path file =
        CLEANED_FILES.resolve(
            Fixtures.text(
                "SELECT object_key FROM psc.evidence_version WHERE evidence_id = ?", evidence));
    Files.writeString(file, TEXT.replace("All", "No"));
    assertThat(call("get_evidence", map("evidenceId", evidence.toString(), "page", 1)).statusCode())
        .isEqualTo(409);

    UUID large =
        AgentEvidence.readable(
            intake,
            world.tenant.id(),
            world.owner,
            assessment,
            "{\"format\":\"text\",\"units\":[{\"name\":\"a.txt\",\"format\":\"text\",\"content\":\""
                + "\\u0001".repeat(20_000)
                + "\"}]}",
            REQ);
    assertThat(call("get_evidence", map("evidenceId", large.toString(), "page", 1)).statusCode())
        .isEqualTo(409);
  }

  @Test
  void theRulePreviewUsesTheSameAnswersAsADecision() {
    // Nothing recorded: no outcome, and the reason a decision would give.
    JsonNode before = data("validate_compliance_rule", map("requirementId", REQ));
    // Recorded, but older than the rule allows.
    assertThat(
            world
                .assessor
                .browser()
                .post(
                    "/api/v1/evidence/records/" + evidence + "/readings",
                    json(
                        map(
                            "evidenceVersion",
                            1,
                            "definitionId",
                            KEYREV,
                            "evidenceDate",
                            TODAY.minusDays(400).toString(),
                            "procedureTypes",
                            List.of("document_review"),
                            "answers",
                            Map.of("performed", true))))
                .statusCode())
        .isEqualTo(201);
    JsonNode outdated = data("validate_compliance_rule", map("requirementId", REQ));
    assertThat(outdated.toString()).contains("not_evaluable", "rationale");
    assertThat(before.toString()).doesNotContain("\"satisfied\"");
  }

  // ---------- Quotes ----------

  @Test
  void aQuoteThatDoesNotStandInTheEvidenceIsRefusedEverywhere() {
    String invented = "All demo keys were reviewed twice";
    HttpResponse<String> refused = call("save_answer_suggestion", answers(true, invented));
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
    assertThat(code(refused)).isEqualTo("GUARDRAIL_REJECTED");

    // From other evidence of the same assessment, although it stands there.
    UUID other =
        AgentEvidence.readable(intake, world.tenant.id(), world.owner, assessment, TEXT, "SDS-1.1");
    Map<String, Object> finding =
        map(
            "requirementId",
            REQ,
            "proposedStatus",
            "not_satisfied",
            "rationale",
            "The review is missing",
            "citations",
            List.of(
                map("kind", "catalogue", "ref", REQ),
                map("kind", "evidence", "ref", evidence.toString())),
            "procedures",
            AgentToolSupport.procedures(REQ, "not_met", evidence),
            "quotes",
            List.of(map("evidenceId", other.toString(), "quote", QUOTE)),
            "evidenceRead",
            read(1));
    assertThat(call("save_draft_finding", finding).statusCode()).isEqualTo(422);
    finding.put("quotes", List.of(map("evidenceId", evidence.toString(), "quote", invented)));
    assertThat(call("save_draft_finding", finding).statusCode()).isEqualTo(422);
    assertThat(
            Fixtures.count("SELECT count(*) FROM psc.ai_suggestion WHERE run_id = ?", run.runId()))
        .isZero();
    assertThat(requirement(world.manager, assessment, REQ).path("finding").asString())
        .isNotEqualTo("assessor_review_required");
  }

  @Test
  void aJudgementIsKeptWithItsQuotesForTheReviewer() {
    data(
        "save_draft_finding",
        map(
            "requirementId",
            REQ,
            "proposedStatus",
            "not_satisfied",
            "rationale",
            "The review is not dated",
            "citations",
            List.of(
                map("kind", "catalogue", "ref", REQ),
                map("kind", "evidence", "ref", evidence.toString())),
            "procedures",
            AgentToolSupport.procedures(REQ, "not_met", evidence),
            "quotes",
            List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)),
            "evidenceRead",
            read(1)));
    JsonNode shown = results(world.assessor).get(0);
    assertThat(shown.path("kind").asString()).isEqualTo("judgement");
    assertThat(shown.path("startedByMe").asBoolean()).isFalse();
    assertThat(shown.path("content").path("quotes").get(0).path("page").asInt()).isEqualTo(1);
    JsonNode procedure = shown.path("content").path("procedures").get(0);
    assertThat(procedure.path("procedureId").asString()).isEqualTo("SDS-1.2.a");
    assertThat(procedure.path("result").asString()).isEqualTo("not_met");
    assertThat(results(world.manager).get(0).path("startedByMe").asBoolean()).isTrue();
    // Nobody decides it here; that is the review's part.
    assertThat(reject(world.assessor, shown.path("suggestionId").asString()).statusCode())
        .isEqualTo(409);
  }

  @Test
  void aJudgementAboutReplacedEvidenceIsRefusedOrMarked() throws Exception {
    data("save_draft_finding", notSatisfied());
    assertThat(results(world.assessor).get(0).path("current").asBoolean()).isTrue();
    // A second version of the same evidence arrives.
    UUID upload = AgentEvidence.parsedReplacement(intake, world.owner, assessment, evidence, REQ);
    Fixtures.exec(
        "INSERT INTO psc.evidence_version SELECT (jsonb_populate_record(v, jsonb_build_object("
            + "'id', gen_random_uuid(), 'version_no', 2, 'object_key', replace(v.object_key, v.upload_id::text, u.id::text),"
            + " 'upload_id', u.id, 'provenance', jsonb_set(v.provenance,"
            + " '{pipeline,intermediateSha256}', to_jsonb(u.intermediate_sha256))))).*"
            + " FROM psc.evidence_version v, psc.evidence_upload u"
            + " WHERE u.id = ? AND v.evidence_id = ?",
        upload,
        evidence);
    Fixtures.exec("UPDATE psc.evidence_record SET current_version_no = 2 WHERE id = ?", evidence);
    try {
      assertThat(results(world.assessor).get(0).path("current").asBoolean()).isFalse();
      // The new version is not assigned to the requirement: it cannot be cited ...
      assertThat(call("save_draft_finding", notSatisfied()).statusCode()).isEqualTo(422);
      // ... and a result that only rests on having read the old one is refused as well.
      Map<String, Object> late = notSatisfied();
      late.put("proposedStatus", "insufficient_evidence");
      late.put("citations", List.of(map("kind", "catalogue", "ref", REQ)));
      late.remove("quotes");
      HttpResponse<String> refused = call("save_draft_finding", late);
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
      assertThat(code(refused)).isEqualTo("CONFLICT");
    } finally {
      // The made-up version would fail the provenance gate, which checks every version there is.
      // It is append-only: only a superuser who switches the triggers off can take it away.
      try (Connection c = Fixtures.superuser();
          Statement sql = c.createStatement()) {
        sql.execute("SET session_replication_role = replica");
        sql.execute(
            "UPDATE psc.evidence_record SET current_version_no = 1 WHERE id = '" + evidence + "'");
        sql.execute(
            "DELETE FROM psc.evidence_version WHERE version_no = 2 AND evidence_id = '"
                + evidence
                + "'");
      }
    }
  }

  @Test
  void anOpinionNamesItsFindingAndQuotesTheEvidence() {
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    run = AgentToolSupport.start(runtime, world.manager, assessment, "verification", REQ);
    String finding = requirement(world.manager, assessment, REQ).path("finding").asString();
    Map<String, Object> agrees =
        map("outcome", "agree", "reasons", "The record shows it", "evidenceRead", read(1));
    agrees.put("finding", finding);
    HttpResponse<String> noQuote = call("propose_verification_result", agrees);
    assertThat(noQuote.statusCode()).as(noQuote.body()).isEqualTo(422);
    agrees.put("quotes", List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)));
    agrees.remove("finding");
    assertThat(call("propose_verification_result", agrees).statusCode()).isEqualTo(422);
    // The finding is another one by now.
    agrees.put("finding", "satisfied");
    HttpResponse<String> changed = call("propose_verification_result", agrees);
    assertThat(changed.statusCode()).as(changed.body()).isEqualTo(409);
    assertThat(code(changed)).isEqualTo("CONFLICT");
    agrees.put("finding", finding);
    agrees.put("evidenceRead", read(2));
    assertThat(code(call("propose_verification_result", agrees))).isEqualTo("CONFLICT");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.verification_result WHERE run_id = ?", run.runId()))
        .isZero();
    agrees.put("evidenceRead", read(1));
    data("propose_verification_result", agrees);
  }

  // ---------- Suggested answers ----------

  @Test
  void aSuggestedAnswerCountsOnlyOnceAnAssessorTakesItOver() {
    String first = suggested(false);
    String id = suggested(true);
    assertThat(status(first)).isEqualTo("replaced");
    assertThat(readings()).isZero();
    assertThat(data("validate_compliance_rule", map("requirementId", REQ)).toString())
        .doesNotContain("\"satisfied\"");

    JsonNode shown = results(world.assessor);
    assertThat(shown).hasSize(1);
    JsonNode answer = shown.get(0).path("content").path("answers").get(0);
    assertThat(answer.path("quote").asString()).isEqualTo(QUOTE);
    assertThat(answer.path("page").asInt()).isEqualTo(1);

    // Whoever supplied the evidence, or has another role, cannot.
    assertThat(takeOver(world.owner, id, true).statusCode()).isEqualTo(403);
    assertThat(takeOver(world.manager, id, true).statusCode()).isEqualTo(403);
    assertThat(status(id)).isEqualTo("open");

    HttpResponse<String> taken = takeOver(world.assessor, id, true);
    assertThat(taken.statusCode()).as(taken.body()).isEqualTo(201);
    assertThat(status(id)).isEqualTo("taken_over");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.ai_suggestion s JOIN psc.evidence_reading r"
                    + " ON r.id = s.result_id WHERE s.id = ?::uuid AND s.decided_by = ?"
                    + " AND r.recorded_by = s.decided_by",
                id,
                world.assessor.userId()))
        .isEqualTo(1);
    // Once only, and the second attempt records nothing.
    HttpResponse<String> again = takeOver(world.assessor, id, true);
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(code(again)).isEqualTo("SUGGESTION_NOT_OPEN");
    assertThat(readings()).isEqualTo(1);
    assertThat(results(world.assessor)).isEmpty();
  }

  @Test
  void onlyWhoCouldTakeItOverRejectsIt() {
    String answers = suggested(true);
    String measure = data("propose_remediation", measure()).path("suggestionId").asString();
    assertThat(reject(world.manager, answers).statusCode()).isEqualTo(403);
    assertThat(reject(world.assessor, measure).statusCode()).isEqualTo(403);
    JsonNode rejected = ok(reject(world.assessor, answers));
    OpenApiSchemas.assertValidResponse("rejectAiSuggestion", "200", rejected);
    ok(reject(world.manager, measure));
    assertThat(status(answers)).isEqualTo("rejected");
    assertThat(status(measure)).isEqualTo("rejected");
    assertThat(takeOver(world.assessor, answers, true).statusCode()).isEqualTo(409);
    assertThat(readings()).isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'rejectAiSuggestion'"
                    + " AND subject_id IN (?, ?)",
                answers,
                measure))
        .isEqualTo(2);
  }

  @Test
  void aWrongQuestionVersionOrRequirementIsRefused() {
    Map<String, Object> body = answers(true, QUOTE);
    body.put("evidenceVersion", 2);
    assertThat(call("save_answer_suggestion", body).statusCode()).isEqualTo(409);
    body = answers(true, QUOTE);
    body.put("requirementId", "SDS-1.1");
    assertThat(call("save_answer_suggestion", body).statusCode()).isEqualTo(404);
    body = answers(true, QUOTE);
    body.put("answers", List.of(map("fact", "unknown_fact", "value", true, "quote", QUOTE)));
    assertThat(call("save_answer_suggestion", body).statusCode()).isEqualTo(400);
    body.put("answers", List.of(map("fact", "performed", "value", 3, "quote", QUOTE)));
    assertThat(call("save_answer_suggestion", body).statusCode()).isEqualTo(400);
    body = answers(true, QUOTE);
    body.put("evidenceDate", map("date", "2026-02-31", "quote", QUOTE));
    assertThat(call("save_answer_suggestion", body).statusCode()).isEqualTo(400);
  }

  // ---------- Measures ----------

  @Test
  void aSuggestedMeasureBecomesOneOnlyWhenAPersonCreatesIt() {
    String id = data("propose_remediation", measure()).path("suggestionId").asString();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.remediation r JOIN psc.assessment_version v"
                    + " ON v.id = r.version_id WHERE v.assessment_id = ?::uuid",
                assessment))
        .isZero();
    String findingId =
        Fixtures.text("SELECT version_id::text FROM psc.ai_suggestion WHERE id = ?::uuid", id)
            + ":"
            + REQ;
    assertThat(takeOver(world.assessor, suggested(false), false).statusCode()).isEqualTo(201);
    ok(
        world
            .assessor
            .browser()
            .post(
                "/api/v1/assessments/" + assessment + "/requirements/" + REQ + "/proposals",
                json(
                    map(
                        "dimension",
                        "finding",
                        "proposedValue",
                        "not_satisfied",
                        "rationale",
                        "The key review is missing.",
                        "evidenceIds",
                        List.of(evidence))),
                Map.of(
                    "If-Match",
                    requirement(world.assessor, assessment, REQ).path("etag").asString())));
    Map<String, Object> plan =
        map(
            "recommendation",
            "Review all keys and record it.",
            "securityImpact",
            "Old keys may stay in use.",
            "priority",
            "high",
            "affectedComponents",
            List.of("key-store"),
            "ownerUserId",
            world.owner.userId(),
            "dueDate",
            TODAY.plusDays(10).toString(),
            "retestRequired",
            false,
            "suggestionId",
            id);
    HttpResponse<String> created =
        world.manager.browser().post("/api/v1/findings/" + findingId + "/remediations", json(plan));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    assertThat(status(id)).isEqualTo("taken_over");
    assertThat(
            Fixtures.text("SELECT result_id::text FROM psc.ai_suggestion WHERE id = ?::uuid", id))
        .isEqualTo(Json.read(created.body()).path("remediationId").asString());
  }

  // ---------- Calls and runs ----------

  private static Map<String, Object> aCall() {
    return map(
        "requirementId",
        REQ,
        "task",
        "validation",
        "model",
        "claude-opus-5-5",
        "modelVersion",
        "claude-opus-5-5",
        "promptVersion",
        "0.3.0",
        "promptDigest",
        "a".repeat(64),
        "tokensIn",
        1200,
        "tokensOut",
        300,
        "costMicros",
        10_800,
        "attempts",
        1,
        "withheldUnits",
        0,
        "latencyMs",
        900,
        "outcome",
        "ok");
  }

  @Test
  void whatACallUsedIsRecordedOnceAndShownWithItsRun() {
    String key = UUID.randomUUID().toString();
    assertThat(call("record_ai_call", key, aCall()).statusCode()).isEqualTo(200);
    assertThat(call("record_ai_call", key, aCall()).statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
                    + " AND details ->> 'outcome' = 'replayed'",
                run.runId().toString()))
        .isEqualTo(1);
    Map<String, Object> changed = aCall();
    changed.put("tokensIn", 1);
    assertThat(call("record_ai_call", key, changed).statusCode()).isEqualTo(409);
    // No room for a prompt or an answer.
    Map<String, Object> chatty = aCall();
    chatty.put("prompt", "text");
    assertThat(call("record_ai_call", chatty).statusCode()).isEqualTo(400);
    suggested(true);

    JsonNode runs =
        ok(world.manager.browser().get("/api/v1/assessments/" + assessment + "/agent-runs"));
    OpenApiSchemas.assertValid("AgentRunList", runs);
    JsonNode listed = runs.path("items").get(0);
    assertThat(listed.path("run").path("runId").asString()).isEqualTo(run.runId().toString());
    assertThat(listed.path("modelCalls").asInt()).isEqualTo(1);
    assertThat(listed.path("costMicros").asInt()).isEqualTo(10_800);
    assertThat(listed.path("openSuggestions").asInt()).isEqualTo(1);
    JsonNode mode = ok(world.manager.browser().get("/api/v1/ai-status"));
    OpenApiSchemas.assertValidResponse("getAiStatus", "200", mode);
  }

  /** A call under way when the run is cancelled costs money too. */
  @Test
  void theLastCallOfACancelledRunIsStillRecordedAndNothingElse() throws Exception {
    Fixtures.exec(
        "UPDATE psc.agent_run SET status = 'cancelled', ended_at = now() WHERE id = ?",
        run.runId());
    assertThat(call("record_ai_call", aCall()).statusCode()).isEqualTo(200);
    HttpResponse<String> other = call("get_applicable_requirements", map());
    assertThat(other.statusCode()).isEqualTo(403);
    assertThat(Json.read(other.body()).path("code").asString()).isEqualTo("RUN_NOT_ACTIVE");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.usage_record WHERE metric = 'ai_cost_micros'"
                    + " AND quantity = 10800 AND subject_id IN (SELECT id FROM psc.ai_call"
                    + " WHERE run_id = ?)",
                run.runId()))
        .isEqualTo(1);
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.agent_run SET created_at = created_at - interval '10 minutes',"
              + " segment_started_at = segment_started_at - interval '10 minutes',"
              + " segment_ends_at = segment_ends_at - interval '10 minutes',"
              + " ended_at = ended_at - interval '6 minutes' WHERE id = '"
              + run.runId()
              + "'");
    }
    assertThat(call("record_ai_call", aCall()).statusCode()).isEqualTo(403);
  }

  @Test
  void reportsOfModelCallsHaveTheirOwnLimit() {
    // The last ten calls are kept for the end of the run.
    Fixtures.exec("UPDATE psc.agent_run SET tool_calls = 490 WHERE id = ?", run.runId());
    assertThat(call("get_applicable_requirements", map()).statusCode()).isEqualTo(429);
    // A run that used up its tools can still say what its last model call cost ...
    Fixtures.exec("UPDATE psc.agent_run SET tool_calls = 500 WHERE id = ?", run.runId());
    assertThat(call("record_ai_call", aCall()).statusCode()).isEqualTo(200);
    assertThat(call("get_applicable_requirements", map()).statusCode()).isEqualTo(429);
    // ... but not without end.
    Fixtures.exec("UPDATE psc.agent_run SET call_reports = 999 WHERE id = ?", run.runId());
    String key = UUID.randomUUID().toString();
    assertThat(call("record_ai_call", key, aCall()).statusCode()).isEqualTo(200);
    // Repeating the same report counts as well.
    assertThat(call("record_ai_call", key, aCall()).statusCode()).isEqualTo(429);
    assertThat(call("record_ai_call", aCall()).statusCode()).isEqualTo(429);
    assertThatThrownBy(() ->
            Fixtures.exec("UPDATE psc.agent_run SET call_reports = 0 WHERE id = ?", run.runId()))
        .hasMessageContaining("agent_run_call_reports");
  }

  @Test
  void theSecondOpinionGetsTheSameEvidenceAndIsKept() {
    // What waits for an assessor is what the second opinion is about.
    data(
        "save_draft_finding",
        map(
            "requirementId",
            REQ,
            "proposedStatus",
            "not_satisfied",
            "rationale",
            "The review is missing",
            "citations",
            List.of(
                map("kind", "catalogue", "ref", REQ),
                map("kind", "evidence", "ref", evidence.toString())),
            "procedures",
            AgentToolSupport.procedures(REQ, "not_met", evidence),
            "quotes",
            List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)),
            "evidenceRead",
            read(1)));
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    run = AgentToolSupport.start(runtime, world.manager, assessment, "verification", REQ);
    assertThat(runtime.started(UUID.fromString(run.threadId())).orElseThrow().input())
        .containsEntry("requirementId", REQ)
        .containsEntry("evidenceIds", evidence.toString())
        .doesNotContainKey("evidenceTruncated");
    JsonNode statuses = data("get_applicable_requirements", map());
    for (JsonNode row : statuses.path("items")) {
      boolean subject = REQ.equals(row.path("requirementId").asString());
      assertThat(row.path("proposedFinding").asString(null))
          .isEqualTo(subject ? "not_satisfied" : null);
    }
    data(
        "propose_verification_result",
        map(
            "outcome",
            "disagree",
            "reasons",
            "The review has no date",
            "finding",
            "not_satisfied",
            "quotes",
            List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)),
            "evidenceRead",
            read(1)));
    JsonNode opinion = results(world.assessor).get(0);
    assertThat(opinion.path("kind").asString()).isEqualTo("second_opinion");
    assertThat(opinion.path("content").path("finding").asString()).isEqualTo("not_satisfied");
    // Whoever accepts the conclusion against the second opinion sees it and has to say why.
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'finding_acceptance' AND status = 'open'",
            assessment);
    assertThat(ok(world.assessor.browser().get("/api/v1/reviews/" + review)).path("details"))
        .anyMatch(d ->
            "ai_opinion".equals(d.path("name").asString())
                && "disagree".equals(d.path("value").asString()));
    HttpResponse<String> silent = AssessmentWorld.decide(world.assessor, review, "approve", null);
    assertThat(silent.statusCode()).as(silent.body()).isEqualTo(400);
    assertThat(silent.body()).contains("RATIONALE_REQUIRED");
    // A verification run suggests no answers.
    assertThat(call("save_answer_suggestion", answers(true, QUOTE)).statusCode()).isEqualTo(403);
  }

  // ---------- Isolation and the database's own rules ----------

  @Test
  void anotherCompanyAndAnotherProductSeeNothing() throws Exception {
    String id = suggested(true);
    AssessmentWorld other =
        new AssessmentWorld(port, Files.createTempDirectory("psc-agent-packs"), "sds-1");
    String path = "/api/v1/assessments/" + assessment;
    for (Actor stranger : List.of(other.assessor, other.manager)) {
      assertThat(stranger.browser().get(path + "/requirements/" + REQ + "/ai-results").statusCode())
          .isEqualTo(404);
      assertThat(stranger.browser().get(path + "/agent-runs").statusCode()).isEqualTo(404);
      assertThat(reject(stranger, id).statusCode()).isEqualTo(404);
    }
    String foreign = other.createAssessment(other.manager);
    ok(propose(other.assessor, foreign, REQ, "applicability", "applicable", "In scope"));
    assertThat(status(id)).isEqualTo("open");
  }

  @Test
  void theDatabaseKeepsSuggestionsAsTheyWereMade() {
    String id = suggested(true);
    assertThatThrownBy(() ->
            Fixtures.exec("UPDATE psc.ai_suggestion SET content = '{}' WHERE id = ?::uuid", id))
        .hasMessageContaining("ai_suggestion_invalid");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.ai_suggestion SET status = 'taken_over', decided_by = ?,"
                    + " decided_at = now(), result_id = gen_random_uuid() WHERE id = ?::uuid",
                world.assessor.userId(),
                id))
        .hasMessageContaining("actor_mismatch");
    assertThatThrownBy(() -> Fixtures.exec("DELETE FROM psc.ai_suggestion WHERE id = ?::uuid", id))
        .isInstanceOf(RuntimeException.class);
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.ai_suggestion (id, tenant_id, version_id, run_id, requirement_id,"
                    + " kind, content, status) SELECT gen_random_uuid(), tenant_id, version_id,"
                    + " run_id, requirement_id, 'measure', '{}', 'open' FROM psc.ai_suggestion"
                    + " WHERE id = ?::uuid",
                id))
        .hasMessageContaining("ai_record_run");
  }
}
