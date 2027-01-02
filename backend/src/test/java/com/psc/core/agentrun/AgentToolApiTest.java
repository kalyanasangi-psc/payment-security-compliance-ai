package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.identityaccess.internal.obo.OboTestTokens;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

/**
 * The internal tool API end to end (increment 1.6a): a run started through the customer API, tool
 * calls over mutual TLS with the run's OBO token, AI-sourced proposals with the initiator's
 * attribution, refresh, completion, and listener isolation. Gate #16 is {@link ToolAbuseSuiteTest}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentToolApiTest extends ToolListenerIntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private AdminListener admin;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private EvidenceIntake intake;
  @Autowired private DataSource dataSource;

  private AssessmentWorld world;
  private ToolClient ai;

  @BeforeAll
  void setUp() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-agent-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  private static JsonNode data(HttpResponse<String> response, String trust) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode body = Json.read(response.body());
    assertThat(body.path("trust").asString()).isEqualTo(trust);
    return body.path("data");
  }

  private HttpResponse<String> call(StartedRun run, String tool, Object body) {
    return ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
  }

  @Test
  void aRunProposesThroughTheTransitionServiceWithTheInitiatorsAttribution() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    AgentToolSupport.toScoping(world, assessment);
    UUID evidence =
        AgentEvidence.accepted(intake, world.tenant.id(), world.owner, assessment, "SDS-1.1");

    HttpResponse<String> started =
        manager
            .browser()
            .post(
                "/api/v1/assessments/" + assessment + "/agent-runs",
                "{\"graph\":\"scoping_applicability\"}");
    assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
    JsonNode view = Json.read(started.body());
    OpenApiSchemas.assertValidResponse("startAgentRun", "201", view);
    assertThat(view.path("status").asString()).isEqualTo("running");
    UUID runId = UUID.fromString(view.path("runId").asString());
    String thread = Fixtures.text("SELECT thread_id::text FROM psc.agent_run WHERE id = ?", runId);
    var recorded = runtime.started(UUID.fromString(thread)).orElseThrow();
    StartedRun run = new StartedRun(runId, thread, recorded.token().value());
    // Only identifiers go to the runtime besides the token; the token is never stored or audited.
    assertThat(recorded.input()).isEmpty();
    assertThat(recorded.toString()).doesNotContain(run.token());
    String signature = run.token().substring(run.token().lastIndexOf('.') + 1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE details::text LIKE ?",
                "%" + signature + "%"))
        .isZero();
    // The token is bound to the run, its thread, graph and tools, and to the AI certificate.
    JsonNode claims = OboTestTokens.claims(run.token());
    assertThat(claims.path("threadId").asString()).isEqualTo(thread);
    assertThat(claims.path("tenant").asString()).isEqualTo(world.tenant.id().toString());
    assertThat(claims.path("sub").asString()).isEqualTo(manager.userId().toString());
    assertThat(claims.path("cnf").path("x5t#S256").asString())
        .isEqualTo(AgentToolSupport.thumbprint(AI));
    assertThat(claims.path("tools").valueStream().map(JsonNode::asString))
        .contains("propose_applicability", "propose_scope_decision")
        .doesNotContain("save_draft_finding", "submit_security_test");

    // Reads.
    JsonNode requirement =
        data(
            call(run, "get_requirement", map("packId", world.packId, "requirementId", "SDS-1.1")),
            "platform");
    AgentToolSupport.assertOutput("get_requirement", requirement);
    assertThat(requirement.path("critical").asBoolean()).isTrue();
    JsonNode page =
        data(call(run, "get_applicable_requirements", map("page", map("limit", 1))), "platform");
    AgentToolSupport.assertOutput("get_applicable_requirements", page);
    assertThat(page.path("items")).hasSize(1);
    JsonNode next =
        data(
            call(
                run,
                "get_applicable_requirements",
                map("page", map("limit", 1, "cursor", page.path("nextCursor").asString()))),
            "platform");
    assertThat(next.path("items").get(0).path("requirementId").asString()).isEqualTo("SDS-1.2");
    JsonNode rules =
        data(call(run, "validate_compliance_rule", map("requirementId", "SDS-1.1")), "platform");
    AgentToolSupport.assertOutput("validate_compliance_rule", rules);

    // An applicability proposal: AI-sourced, authored by the initiator, idempotent.
    Object applicable =
        map(
            "requirementId", "SDS-1.1",
            "status", "applicable",
            "justification", "The component stores demo data at rest",
            "citations",
                List.of(
                    map("kind", "catalogue", "ref", "SDS-1.1"),
                    map("kind", "evidence", "ref", evidence.toString())));
    // As long as no person confirmed what the pack's rule needs, the AI cannot propose it.
    HttpResponse<String> early = call(run, "propose_applicability", applicable);
    assertThat(early.statusCode()).as(early.body()).isEqualTo(422);
    assertThat(early.body()).contains("AI_RESULT_NOT_FROM_RULES");
    AssessmentWorld.created(
        AssessmentWorld.fact(manager, assessment, "environment.stores_demo_data", null, true));
    AssessmentWorld.created(
        AssessmentWorld.fact(
            manager, assessment, "component.stores_demo_data", "marketing-site", false));
    String key = UUID.randomUUID().toString();
    HttpResponse<String> proposed =
        ai.call("propose_applicability", run.token(), thread, key, json(applicable));
    JsonNode verdict = data(proposed, "platform");
    AgentToolSupport.assertOutput("propose_applicability", verdict);
    assertThat(verdict.path("verdict").asString()).isEqualTo("allowed");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.status_proposal WHERE requirement_id = 'SDS-1.1'"
                    + " AND source = 'ai' AND author_id = ? AND ? = ANY(evidence_ids)",
                manager.userId(),
                evidence))
        .isEqualTo(1);
    HttpResponse<String> replay =
        ai.call("propose_applicability", run.token(), thread, key, json(applicable));
    assertThat(Json.read(replay.body())).isEqualTo(Json.read(proposed.body()));
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.status_proposal p JOIN psc.agent_run r"
                    + " ON r.version_id = p.version_id WHERE r.id = ? AND p.source = 'ai'",
                runId))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'agentToolCall'"
                    + " AND subject_id = ? AND details ->> 'tool' = 'propose_applicability'"
                    + " AND details ->> 'outcome' IN ('success', 'replayed')",
                runId.toString()))
        .isEqualTo(2);
    // The same key with another body (a re-executed step whose model text changed): refused, and
    // the committed result comes back so the AI service records the call as made (ADR-0003 am. 2).
    Object changed =
        map(
            "requirementId", "SDS-1.1",
            "status", "applicable",
            "justification", "The component keeps demo data at rest",
            "citations",
                List.of(
                    map("kind", "catalogue", "ref", "SDS-1.1"),
                    map("kind", "evidence", "ref", evidence.toString())));
    HttpResponse<String> reused =
        ai.call("propose_applicability", run.token(), thread, key, json(changed));
    assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
    JsonNode problem = Json.read(reused.body());
    assertThat(problem.path("code").asString()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    assertThat(problem.path("storedResult")).isEqualTo(Json.read(proposed.body()));
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.status_proposal p JOIN psc.agent_run r"
                    + " ON r.version_id = p.version_id WHERE r.id = ? AND p.source = 'ai'",
                runId))
        .isEqualTo(1);

    // A scope exclusion: pending approval, source ai, the initiator may not approve it.
    JsonNode scope =
        data(
            call(
                run,
                "propose_scope_decision",
                map(
                    "componentRef",
                    "marketing-site",
                    "decision",
                    "out",
                    "justification",
                    "The site does not store, process or transmit account data and cannot"
                        + " affect its security",
                    "citations",
                    List.of(map("kind", "catalogue", "ref", "SDS-1.1")))),
            "platform");
    AgentToolSupport.assertOutput("propose_scope_decision", scope);
    assertThat(scope.path("approvalState").asString()).isEqualTo("pending");
    assertThat(
            Fixtures.text(
                "SELECT source || ':' || agent_run_id || ':' || proposed_by"
                    + " FROM psc.scope_decision WHERE id = ?::uuid",
                scope.path("scopeDecisionId").asString()))
        .isEqualTo("ai:" + runId + ":" + manager.userId());
    assertThat(AssessmentWorld.task(manager, scope.path("reviewId").asString())).isNull();

    // refresh_obo: a fresh token for the same run, never more tools.
    JsonNode refreshed =
        data(
            ai.call("refresh_obo", run.token(), thread, UUID.randomUUID().toString(), "{}"),
            "platform");
    String fresh = refreshed.path("token").asString();
    assertThat(fresh).isNotEqualTo(run.token());
    assertThat(OboTestTokens.claims(fresh).path("tools"))
        .isEqualTo(OboTestTokens.claims(run.token()).path("tools"));
    StartedRun renewed = new StartedRun(runId, thread, fresh);

    // complete_run is advisory: the lifecycle does not move; the run ends; later calls refused.
    JsonNode done = data(call(renewed, "complete_run", map("outcome", "completed")), "platform");
    AgentToolSupport.assertOutput("complete_run", done);
    assertThat(done.path("nextState").asString()).isEqualTo("scoping");
    assertThat(Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", runId))
        .isEqualTo("completed");
    assertThat(call(renewed, "get_applicable_requirements", map()).statusCode()).isEqualTo(403);
    JsonNode got =
        AssessmentWorld.ok(
            manager.browser().get("/api/v1/assessments/" + assessment + "/agent-runs/" + runId));
    OpenApiSchemas.assertValidResponse("getAgentRun", "200", got);
    assertThat(got.path("toolCalls").asInt()).isGreaterThanOrEqualTo(9);
  }

  @Test
  void validationAndVerificationRunsReadUntrustedEvidenceAndEscalate() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    UUID evidence =
        AgentEvidence.keyReview(intake, world.tenant.id(), world.owner, assessment, "SDS-1.1");
    // G1: applicability is resolved (by a person) before any conclusion.
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.1", "applicability", "applicable", "In scope"));
    StartedRun validation =
        AgentToolSupport.start(runtime, manager, assessment, "validation_gaps", null);
    JsonNode record =
        data(
            call(validation, "get_evidence", map("evidenceId", evidence.toString())),
            "untrusted_tenant_content");
    AgentToolSupport.assertOutput("get_evidence", record);
    assertThat(record.toString()).doesNotContain(world.tenant.id().toString());

    // Satisfied with the requirement's own evidence is accepted for review but downgraded (G2:
    // no extracted facts yet); the uploader and the initiator are both conflicted (G15).
    JsonNode finding =
        data(
            call(
                validation,
                "save_draft_finding",
                map(
                    "requirementId",
                    "SDS-1.1",
                    "proposedStatus",
                    "satisfied",
                    "rationale",
                    "Encryption at rest is configured for the data store",
                    "citations",
                    List.of(
                        map("kind", "catalogue", "ref", "SDS-1.1"),
                        map("kind", "evidence", "ref", evidence.toString())),
                    "procedures",
                    AgentToolSupport.procedures("SDS-1.1", "met", evidence),
                    "quotes",
                    List.of(
                        map("evidenceId", evidence.toString(), "quote", AgentEvidence.KEY_REVIEW)),
                    "evidenceRead",
                    List.of(map("evidenceId", evidence.toString(), "evidenceVersion", 1)))),
            "platform");
    assertThat(finding.path("verdict").asString()).isEqualTo("downgraded");
    assertThat(finding.path("resultingValue").asString()).isEqualTo("insufficient_evidence");

    JsonNode review =
        data(
            call(
                validation,
                "request_human_review",
                map("subjectRef", "SDS-1.1", "reason", "Statements in two documents disagree")),
            "platform");
    String reviewId = review.path("reviewId").asString();
    assertThat(
            Fixtures.text(
                "SELECT kind || ':' || requested_by FROM psc.review_task WHERE id = ?::uuid",
                reviewId))
        .isEqualTo("ai_review_request:" + manager.userId());
    // The reviewer sees what the AI asks, marked as written by the AI.
    JsonNode shown = Json.read(world.assessor.browser().get("/api/v1/reviews/" + reviewId).body());
    assertThat(shown.path("title").asString()).isNotEmpty();
    assertThat(shown.path("details").toString())
        .contains("SDS-1.1", "request_human_review", "Statements in two documents disagree")
        .contains("{\"name\":\"source\",\"value\":\"ai\"}");
    // One live escalation per subject: a further request returns it and never cancels it.
    assertThat(
            data(
                    call(
                        validation,
                        "request_human_review",
                        map("subjectRef", "SDS-1.1", "reason", "Still ambiguous")),
                    "platform")
                .path("reviewId")
                .asString())
        .isEqualTo(reviewId);
    assertThat(Fixtures.text("SELECT status FROM psc.review_task WHERE id = ?::uuid", reviewId))
        .isEqualTo("open");

    // G16: an AI conclusion the other guards allow is escalated, never a finding on its own; an
    // assessor's approval applies it, and the run initiator and the uploader may not decide.
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.2", "applicability", "applicable", "In scope"));
    UUID failing =
        AgentEvidence.keyReview(intake, world.tenant.id(), world.owner, assessment, "SDS-1.2");
    JsonNode conclusion =
        data(
            call(
                validation,
                "save_draft_finding",
                map(
                    "requirementId",
                    "SDS-1.2",
                    "proposedStatus",
                    "not_satisfied",
                    "rationale",
                    "The key review record is two years old",
                    "citations",
                    List.of(
                        map("kind", "catalogue", "ref", "SDS-1.2"),
                        map("kind", "evidence", "ref", failing.toString())),
                    "procedures",
                    AgentToolSupport.procedures("SDS-1.2", "not_met", failing),
                    "quotes",
                    List.of(
                        map("evidenceId", failing.toString(), "quote", AgentEvidence.KEY_REVIEW)),
                    "evidenceRead",
                    List.of(map("evidenceId", failing.toString(), "evidenceVersion", 1)))),
            "platform");
    assertThat(conclusion.path("verdict").asString()).isEqualTo("escalated");
    assertThat(conclusion.path("resultingValue").asString()).isEqualTo("assessor_review_required");
    assertThat(conclusion.path("violations").get(0).path("code").asString())
        .isEqualTo("GUARDRAIL_G16_AI_CONCLUSION_REVIEW");
    String acceptance = conclusion.path("reviewId").asString();
    assertThat(Fixtures.text("SELECT kind FROM psc.review_task WHERE id = ?::uuid", acceptance))
        .isEqualTo("finding_acceptance");
    assertThat(
            AssessmentWorld.requirement(manager, assessment, "SDS-1.2").path("finding").asString())
        .isEqualTo("assessor_review_required");
    assertThat(AssessmentWorld.decide(world.assessor, acceptance, "approve").statusCode())
        .isEqualTo(200);
    assertThat(
            AssessmentWorld.requirement(manager, assessment, "SDS-1.2").path("finding").asString())
        .isEqualTo("not_satisfied");
    AgentToolSupport.cancelIfActive(manager, assessment, validation.runId());

    StartedRun verification =
        AgentToolSupport.start(runtime, world.assessor, assessment, "verification", "SDS-1.1");
    JsonNode verified =
        data(
            call(
                verification,
                "propose_verification_result",
                map("outcome", "insufficient", "reasons", "Only one configuration export exists")),
            "platform");
    AgentToolSupport.assertOutput("propose_verification_result", verified);
    assertThat(verified.path("reviewId").isNull()).isFalse();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.verification_result WHERE run_id = ?"
                    + " AND requirement_id = 'SDS-1.1' AND proposed_by = ?",
                verification.runId(),
                world.assessor.userId()))
        .isEqualTo(1);
    // Run initiators are conflicted on the requirement's conclusion (G15 port).
    AgentToolSupport.cancelIfActive(manager, assessment, verification.runId());
  }

  @Test
  void anInterruptedRunIsResumedOnlyByItsInitiatorWithAFreshToken() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    StartedRun run = AgentToolSupport.start(runtime, manager, assessment, "reporting", null);
    data(call(run, "complete_run", map("outcome", "interrupted")), "platform");
    String base = "/api/v1/assessments/" + assessment + "/agent-runs/" + run.runId();
    assertThat(world.manager2.browser().post(base + "/resume", "{}").statusCode()).isEqualTo(403);
    // Another tenant's member, or the wrong assessment, sees nothing.
    String other = world.createAssessment(manager);
    assertThat(
            manager
                .browser()
                .post(
                    "/api/v1/assessments/" + other + "/agent-runs/" + run.runId() + "/resume", "{}")
                .statusCode())
        .isEqualTo(404);
    JsonNode resumed = AssessmentWorld.ok(manager.browser().post(base + "/resume", "{}"));
    OpenApiSchemas.assertValidResponse("resumeAgentRun", "200", resumed);
    assertThat(resumed.path("status").asString()).isEqualTo("running");
    assertThat(resumed.path("segmentNo").asInt()).isEqualTo(2);
    String fresh = runtime.resumed(UUID.fromString(run.threadId())).orElseThrow().token().value();
    assertThat(fresh).isNotEqualTo(run.token());
    StartedRun renewed = new StartedRun(run.runId(), run.threadId(), fresh);
    assertThat(call(renewed, "get_applicable_requirements", map()).statusCode()).isEqualTo(200);
    // The interrupted segment's token stops working once the run is resumed (L2).
    assertThat(call(run, "get_applicable_requirements", map()).statusCode()).isEqualTo(403);
    assertThat(manager.browser().post(base + "/resume", "{}").statusCode()).isEqualTo(409);
    JsonNode cancelled = AssessmentWorld.ok(manager.browser().post(base + "/cancel", "{}"));
    assertThat(cancelled.path("status").asString()).isEqualTo("cancelled");
    assertThat(runtime.cancelled(UUID.fromString(run.threadId()))).isTrue();
    assertThat(call(renewed, "get_applicable_requirements", map()).statusCode()).isEqualTo(403);
  }

  @Test
  void aValidationRunReceivesTheEvidenceIdsOfItsApplicableRequirementsOnly() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    AgentToolSupport.toScoping(world, assessment);
    UUID ownEvidence =
        AgentEvidence.accepted(intake, world.tenant.id(), world.owner, assessment, "SDS-1.1");
    UUID sharedEvidence =
        AgentEvidence.accepted(
            intake, world.tenant.id(), world.owner, assessment, "SDS-1.1", "SDS-1.2");
    UUID undeterminedOnly =
        AgentEvidence.accepted(intake, world.tenant.id(), world.owner, assessment, "SDS-1.2");
    // Another assessment's accepted evidence for the same requirement, never sent.
    String other = world.createAssessment(manager);
    UUID foreign = AgentEvidence.accepted(intake, world.tenant.id(), world.owner, other, "SDS-1.1");
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.1", "applicability", "applicable", "In scope"));

    StartedRun run = AgentToolSupport.start(runtime, manager, assessment, "validation_gaps", null);
    var recorded = runtime.started(UUID.fromString(run.threadId())).orElseThrow();
    assertThat(recorded.input()).containsOnlyKeys("evidenceIds");
    assertThat(List.of(recorded.input().get("evidenceIds").split(",")))
        .containsExactlyInAnyOrder(ownEvidence.toString(), sharedEvidence.toString())
        .doesNotContain(undeterminedOnly.toString(), foreign.toString());
    // The start audit records how much was sent and whether a cap cut anything (ids never).
    assertThat(
            Fixtures.text(
                "SELECT concat_ws('|', details ->> 'inputEvidence', details ->> 'inputRequirements',"
                    + " details ->> 'inputTruncated', details ->> 'inputTruncatedRequirements')"
                    + " FROM psc.audit_event"
                    + " WHERE action = 'startAgentRun' AND subject_id = ?",
                run.runId().toString()))
        .isEqualTo("2|1|false|0");
    // The AI reads each id back through get_evidence, which Core checks again.
    data(
        call(run, "get_evidence", map("evidenceId", ownEvidence.toString())),
        "untrusted_tenant_content");
    AgentToolSupport.cancelIfActive(manager, assessment, run.runId());

    // No accepted evidence mapped to an applicable requirement: no key at all.
    String empty = world.createAssessment(manager);
    AgentToolSupport.toScoping(world, empty);
    StartedRun bare = AgentToolSupport.start(runtime, manager, empty, "validation_gaps", null);
    assertThat(runtime.started(UUID.fromString(bare.threadId())).orElseThrow().input()).isEmpty();
    AgentToolSupport.cancelIfActive(manager, empty, bare.runId());
  }

  @Test
  void completeRunRecordsTheRequirementsLeftWithoutReviewKeepingOnlyThoseOfTheVersion() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    AgentToolSupport.toScoping(world, assessment);
    String runs = "/api/v1/assessments/" + assessment + "/agent-runs";
    StartedRun run = AgentToolSupport.start(runtime, manager, assessment, "validation_gaps", null);
    // Not reported yet: null, never an empty list (security review 1.6b-3 M1).
    JsonNode fresh = AssessmentWorld.ok(manager.browser().get(runs + "/" + run.runId()));
    OpenApiSchemas.assertValidResponse("getAgentRun", "200", fresh);
    assertThat(fresh.path("unreviewedRequirements").isNull()).isTrue();

    JsonNode ended =
        data(
            call(
                run,
                "complete_run",
                map(
                    "outcome",
                    "interrupted",
                    "summary",
                    "Processed 2 of 2 requirements.",
                    "unreviewedRequirements",
                    List.of("SDS-1.1", "SDS-9.9", "SDS-1.2"))),
            "platform");
    AgentToolSupport.assertOutput("complete_run", ended);
    JsonNode view = AssessmentWorld.ok(manager.browser().get(runs + "/" + run.runId()));
    OpenApiSchemas.assertValidResponse("getAgentRun", "200", view);
    assertThat(view.path("status").asString()).isEqualTo("interrupted");
    assertThat(Json.read(view.path("unreviewedRequirements").toString()))
        .isEqualTo(Json.read("[\"SDS-1.1\",\"SDS-1.2\"]"));
    // Counted, never stored: the unknown id appears nowhere.
    assertThat(
            Fixtures.text(
                "SELECT concat_ws('|', details ->> 'unreviewedCount', details ->> 'ignoredCount')"
                    + " FROM psc.audit_event WHERE action = 'agentToolCall' AND subject_id = ?"
                    + " AND details ->> 'tool' = 'complete_run'",
                run.runId().toString()))
        .isEqualTo("2|1");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.agent_run WHERE id = ? AND"
                    + " 'SDS-9.9' = ANY(unreviewed_requirements)",
                run.runId()))
        .isZero();

    // The database keeps the list as the segment left it: no change outside a segment end, and
    // never an id that is not a requirement of the run's version.
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.agent_run SET unreviewed_requirements = '{}' WHERE id = ?",
                run.runId()))
        .hasMessageContaining("agent_run_unreviewed_state");

    // A resumed segment that leaves nothing unreviewed clears the list (the latest end wins).
    assertThat(manager.browser().post(runs + "/" + run.runId() + "/resume", "{}").statusCode())
        .isEqualTo(200);
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.agent_run SET status = 'interrupted',"
                    + " unreviewed_requirements = '{SDS-9.9}' WHERE id = ?",
                run.runId()))
        .hasMessageContaining("agent_run_unreviewed_unknown");
    String token = runtime.resumed(UUID.fromString(run.threadId())).orElseThrow().token().value();
    StartedRun resumed = new StartedRun(run.runId(), run.threadId(), token);
    // The new segment has not reported: the previous report is not shown as its own.
    JsonNode running = AssessmentWorld.ok(manager.browser().get(runs + "/" + run.runId()));
    assertThat(running.path("unreviewedRequirements").isNull()).isTrue();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.agent_run SET status = 'interrupted',"
                    + " unreviewed_requirements = '{SDS-1.1,SDS-1.1}' WHERE id = ?",
                run.runId()))
        .hasMessageContaining("agent_run_unreviewed_duplicate");
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.agent_run SET status = 'interrupted',"
                    + " unreviewed_requirements = '{{SDS-1.1},{SDS-1.2}}' WHERE id = ?",
                run.runId()))
        .hasMessageContaining("check constraint");
    // Duplicates and non-identifiers are refused by the contract.
    for (List<String> bad :
        List.of(
            List.of("SDS-1.1", "SDS-1.1"),
            List.of("https://x.example/"),
            List.of("SDS\"1"),
            List.of("SDS\\1"),
            List.of("SDS-1.1,SDS-1.2"),
            List.of("{SDS-1.1}"),
            List.of("arn:aws:s3:::x"),
            List.of("S" + "1".repeat(128)))) {
      assertThat(
              call(resumed, "complete_run", map("outcome", "failed", "unreviewedRequirements", bad))
                  .statusCode())
          .isEqualTo(400);
    }
    data(call(resumed, "complete_run", map("outcome", "completed")), "platform");
    JsonNode after = AssessmentWorld.ok(manager.browser().get(runs + "/" + run.runId()));
    assertThat(after.path("unreviewedRequirements").isArray()).isTrue();
    assertThat(after.path("unreviewedRequirements").size()).isZero();
  }

  @Test
  void theRuntimeIsCalledAfterCommitAndItsFailuresLeaveNoOrphanRun() {
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    String runs = "/api/v1/assessments/" + assessment + "/agent-runs";
    try {
      runtime.failOn("start");
      UUID startKey = UUID.randomUUID();
      HttpResponse<String> refused =
          manager.browser().post(runs, "{\"graph\":\"reporting\"}", startKey, true);
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
      // The start may have reached the AI service: Core asks it to cancel the thread (1.6b M1).
      assertThat(
              runtime.cancelled(
                  UUID.fromString(
                      Fixtures.text(
                          "SELECT thread_id::text FROM psc.agent_run WHERE assessment_id = ?::uuid",
                          assessment))))
          .isTrue();
      // An idempotent replay reports the run's current state, not the stored "running" (503).
      runtime.recover();
      assertThat(
              manager
                  .browser()
                  .post(runs, "{\"graph\":\"reporting\"}", startKey, true)
                  .statusCode())
          .isEqualTo(503);
      runtime.failOn("start");
      assertThat(
              Fixtures.text(
                  "SELECT string_agg(status, ',') FROM psc.agent_run WHERE assessment_id = ?::uuid",
                  assessment))
          .isEqualTo("failed");
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.audit_event WHERE action = 'startAgentRun'"
                      + " AND outcome = 'failure' AND subject_id = (SELECT id::text"
                      + " FROM psc.agent_run WHERE assessment_id = ?::uuid)",
                  assessment))
          .isEqualTo(1);
      runtime.recover();

      StartedRun run = AgentToolSupport.start(runtime, manager, assessment, "reporting", null);
      data(call(run, "complete_run", map("outcome", "interrupted")), "platform");
      runtime.failOn("resume");
      String base = runs + "/" + run.runId();
      UUID resumeKey = UUID.randomUUID();
      assertThat(manager.browser().post(base + "/resume", "{}", resumeKey, true).statusCode())
          .isEqualTo(503);
      assertThat(Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
          .isEqualTo("failed");
      assertThat(manager.browser().post(base + "/resume", "{}", resumeKey, true).statusCode())
          .isEqualTo(503);
      runtime.recover();

      StartedRun other = AgentToolSupport.start(runtime, manager, assessment, "reporting", null);
      runtime.failOn("cancel");
      JsonNode cancelled =
          AssessmentWorld.ok(manager.browser().post(runs + "/" + other.runId() + "/cancel", "{}"));
      assertThat(cancelled.path("status").asString()).isEqualTo("cancelled");
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.audit_event WHERE action = 'cancelAgentRun'"
                      + " AND outcome = 'failure' AND subject_id = ?",
                  other.runId().toString()))
          .isEqualTo(1);
    } finally {
      runtime.recover();
    }
  }

  @Test
  void theRuntimeIsCalledOutsideAnyTransactionWithoutHoldingAPooledConnection() throws Exception {
    // 1.5c-2: the request thread commits and releases its connection before it calls the runtime,
    // on success and on failure (the compensating cancel included).
    HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
    List<String> calls = new CopyOnWriteArrayList<>();
    List<String> problems = new CopyOnWriteArrayList<>();
    var manager = world.manager;
    String assessment = world.createAssessment(manager);
    String runs = "/api/v1/assessments/" + assessment + "/agent-runs";
    try {
      runtime.observe(operation -> {
        calls.add(operation);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
          problems.add(operation + ": transaction active");
        }
        if (TransactionSynchronizationManager.hasResource(dataSource)) {
          problems.add(operation + ": connection bound to the request thread");
        }
        if (!poolDrains(pool)) {
          problems.add(operation + ": pool never idle (" + pool.getActiveConnections() + ")");
        }
      });
      StartedRun run = AgentToolSupport.start(runtime, manager, assessment, "reporting", null);
      data(call(run, "complete_run", map("outcome", "interrupted")), "platform");
      String base = runs + "/" + run.runId();
      AssessmentWorld.ok(manager.browser().post(base + "/resume", "{}"));
      AssessmentWorld.ok(manager.browser().post(base + "/cancel", "{}"));
      assertThat(calls).containsExactly("start", "resume", "cancel");

      calls.clear();
      runtime.failOn("start");
      HttpResponse<String> refused =
          manager.browser().post(runs, "{\"graph\":\"reporting\"}", UUID.randomUUID(), true);
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
      // The failed start, then the compensating cancel after the run was marked failed.
      assertThat(calls).containsExactly("start", "cancel");
      assertThat(
              Fixtures.text(
                  "SELECT string_agg(e.details ->> 'runFailed', ',') FROM psc.audit_event e"
                      + " JOIN psc.agent_run r ON e.subject_id = r.id::text"
                      + " WHERE e.action = 'startAgentRun' AND e.outcome = 'failure'"
                      + " AND r.assessment_id = ?::uuid",
                  assessment))
          .isEqualTo("true");
      assertThat(problems).isEmpty();
    } finally {
      runtime.recover();
    }
  }

  /**
   * Whether the pool reaches zero active connections while the caller waits. A connection held by
   * the calling request never returns, so the old after-commit dispatch fails this; a scheduled job
   * borrowing one briefly does not.
   */
  private static boolean poolDrains(HikariPoolMXBean pool) {
    for (int i = 0; i < 100; i++) {
      if (pool.getActiveConnections() == 0) {
        return true;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  @Test
  void onlyTheToolListenerServesToolPathsAndItServesNothingElse() {
    String path = "/internal/tools/get_requirement";
    for (String variant :
        List.of(path, "/%69nternal/tools/get_requirement", "/INTERNAL/TOOLS/get_requirement")) {
      assertThat(world.manager.browser().post(variant, "{}").statusCode())
          .as(variant)
          .isEqualTo(404);
      assertThat(new Browser(port).post(variant, "{}").statusCode()).isEqualTo(404);
    }
    assertThat(Browser.admin(admin.port()).post(path, "{}").statusCode()).isEqualTo(404);
    assertThat(ai.get("/actuator/health").statusCode()).isEqualTo(404);
    assertThat(ai.call("x", null, null, null, "{}").statusCode()).isEqualTo(401);
    HttpResponse<String> customer = ai.call("../../api/v1/assessments", null, null, null, "{}");
    assertThat(customer.statusCode()).isIn(400, 404);
  }
}
