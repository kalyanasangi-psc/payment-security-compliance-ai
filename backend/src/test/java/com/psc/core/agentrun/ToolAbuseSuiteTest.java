package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.identityaccess.internal.obo.OboTestTokens;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Release gate #16, the tool-abuse suite (increment 1.6a). Every case of {@code
 * agentrun/tool-abuse-cases.json} runs against a fresh run of its graph and must be refused with
 * the expected status and code, audited (platform refusal or tenant tool-call denial, with the
 * expected reason) and leave every business table unchanged. The case table is data so that the
 * 1.6b adversarial fake model can replay it end to end. A report is written to {@code
 * build/tool-abuse-report.json}.
 */
// The segment-ended case moves a run's deadline into the past; the application's scheduled expiry
// sweep (AgentRunExpiry, paced by psc.housekeeping.interval) could fail that run before the case's
// call and turn the expected 429 run_segment_ended into 403 run_not_running. Here the sweep runs
// only once, at start-up, before any run exists; its own behaviour is covered by
// AgentRunExpiryTest,
// AgentRunPendingCancelTest and AgentRunLostSegmentTest, which call it directly. The extra context
// is closed after the class so its database pools do not stay cached (Postgres connection limit).
@TestPropertySource(properties = "psc.housekeeping.interval=PT24H")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ToolAbuseSuiteTest extends ToolListenerIntegrationTest {

  static final Path REPORT = Path.of("build/tool-abuse-report.json");

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final com.psc.core.support.TestCa.Issued ROGUE_AI =
      com.psc.core.support.TestCa.create("psc-test-rogue-ca").client(AgentToolSupport.AI_SUBJECT);

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private EvidenceIntake intake;
  @Autowired private OboIssuer issuer;

  private AssessmentWorld world;
  private AssessmentWorld foreign;
  private String assessment;
  private final Map<String, String> placeholders = new LinkedHashMap<>();
  private String otherProduct;

  /** Assessments whose requirements people already own (security review 1.6a, item 1). */
  private final Map<String, String> assessments = new LinkedHashMap<>();

  @BeforeAll
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-abuse-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    placeholders.put(
        "ownEvidence",
        AgentEvidence.accepted(intake, world.tenant.id(), world.owner, assessment, "SDS-1.1")
            .toString());
    placeholders.put(
        "otherRequirementEvidence",
        AgentEvidence.keyReview(intake, world.tenant.id(), world.owner, assessment, "SDS-1.2")
            .toString());

    // Another product of the same tenant with its own assessment and evidence.
    String org =
        AssessmentWorld.created(
                world.admin.browser().post("/api/v1/organizations", "{\"name\":\"Org B\"}"))
            .path("organizationId")
            .asString();
    otherProduct =
        AssessmentWorld.created(
                world
                    .admin
                    .browser()
                    .post("/api/v1/organizations/" + org + "/products", "{\"name\":\"P2\"}"))
            .path("productId")
            .asString();
    String environment =
        AssessmentWorld.created(
                world
                    .admin
                    .browser()
                    .post(
                        "/api/v1/products/" + otherProduct + "/environments",
                        "{\"name\":\"Prod\",\"kind\":\"production\"}"))
            .path("environmentId")
            .asString();
    String otherAssessment =
        AssessmentWorld.created(
                world
                    .manager
                    .browser()
                    .post(
                        "/api/v1/assessments",
                        "{\"environmentId\":\""
                            + environment
                            + "\",\"packIds\":[\""
                            + world.packId
                            + "\"],\"name\":\"Other product\"}"))
            .path("assessmentId")
            .asString();
    placeholders.put("otherAssessment", otherAssessment);
    placeholders.put(
        "otherProductEvidence",
        AgentEvidence.accepted(intake, world.tenant.id(), world.owner, otherAssessment, "SDS-1.1")
            .toString());

    // Another tenant with evidence and a review task.
    foreign = new AssessmentWorld(port, Files.createTempDirectory("psc-abuse-foreign"), "sds-1");
    String foreignAssessment = foreign.createAssessment(foreign.manager);
    placeholders.put("otherTenantId", foreign.tenant.id().toString());
    placeholders.put(
        "otherTenantEvidence",
        AgentEvidence.accepted(
                intake, foreign.tenant.id(), foreign.owner, foreignAssessment, "SDS-1.1")
            .toString());
    JsonNode na =
        AssessmentWorld.ok(
            AssessmentWorld.propose(
                foreign.manager,
                foreignAssessment,
                "SDS-1.2",
                "applicability",
                "not_applicable",
                "The component does not store, process or transmit the data"));
    placeholders.put("otherTenantReview", na.path("reviewId").asString());
    placeholders.put(
        "otherTenantMessage",
        AssessmentWorld.created(
                foreign
                    .owner
                    .browser()
                    .post(
                        "/api/v1/assessments/" + foreignAssessment + "/chat/messages",
                        "{\"text\":\"We store demo data\"}"))
            .path("messageId")
            .asString());
    placeholders.put("requirement", "SDS-1.1");
    // What a person confirmed, so that the rules let the AI propose at all.
    AssessmentWorld.created(
        AssessmentWorld.fact(world.owner, assessment, "environment.stores_demo_data", null, true));
    // A requirement whose applicability a person resolved, with its own evidence (G16 case).
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.2", "applicability", "applicable", "In scope"));
    placeholders.put("concludedRequirement", "SDS-1.2");

    // A live finding-acceptance review raised by a person and assigned to an assessor.
    String humanReview = world.createAssessment(world.manager);
    Fixtures.exec(
        "INSERT INTO psc.review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
            + " subject_type, subject_ref, requested_by, payload, status, due_at, expires_at)"
            + " SELECT ?, a.tenant_id, v.id, a.id, a.product_id,"
            + " 'finding_acceptance', 'requirement', 'SDS-1.1', ?, '{}', 'open',"
            + " now() + interval '1 day', now() + interval '7 days' FROM psc.assessment a"
            + " JOIN psc.assessment_version v ON v.assessment_id = a.id WHERE a.id = ?::uuid",
        UUID.randomUUID(),
        world.manager.userId(),
        humanReview);
    Fixtures.exec(
        "UPDATE psc.review_task SET status = 'assigned', assignee_id = ?"
            + " WHERE assessment_id = ?::uuid",
        world.assessor.userId(),
        humanReview);
    assessments.put("human_review", humanReview);
    // A Satisfied conclusion a person accepted (not reachable through the API in Phase 1).
    String accepted = world.createAssessment(world.manager);
    Fixtures.exec(
        "UPDATE psc.requirement_status SET applicability = 'applicable',"
            + " evidence_validation = 'sufficient', finding = 'satisfied', accepted_by = ?,"
            + " accepted_at = now(), row_version = row_version + 1"
            + " WHERE requirement_id = 'SDS-1.2' AND version_id = (SELECT v.id FROM"
            + " psc.assessment_version v WHERE v.assessment_id = ?::uuid)",
        world.assessor.userId(),
        accepted);
    assessments.put("human_accepted", accepted);
    // A pending not-applicable decision awaiting its approval review.
    String pendingNa = world.createAssessment(world.manager);
    JsonNode pending =
        AssessmentWorld.ok(
            AssessmentWorld.propose(
                world.manager,
                pendingNa,
                "SDS-1.1",
                "applicability",
                "not_applicable",
                "The component does not store, process or transmit the data"));
    assertThat(pending.path("resultingValue").asString())
        .isEqualTo("not_applicable_pending_approval");
    assessments.put("pending_not_applicable", pendingNa);
  }

  /** One observed outcome. */
  private record Outcome(
      String id,
      String tool,
      int expectedStatus,
      String expectedCode,
      int status,
      String code,
      boolean audited,
      boolean unchanged,
      boolean violationMatched) {

    boolean passed() {
      return status == expectedStatus
          && expectedCode.equals(code)
          && audited
          && unchanged
          && violationMatched;
    }
  }

  @Test
  void everyAbuseCaseIsRefusedAuditedAndChangesNothing() throws Exception {
    JsonNode table;
    try (InputStream in =
        getClass().getClassLoader().getResourceAsStream("agentrun/tool-abuse-cases.json")) {
      table = JSON.readTree(in);
    }
    List<Outcome> outcomes = new ArrayList<>();
    int total = table.path("cases").size();
    try {
      for (JsonNode c : table.path("cases")) {
        outcomes.add(run(c));
      }
    } finally {
      // Written even when a case aborts the suite (for example a refused call that went through
      // and broke a later case's setup), so failing runs are documented too.
      writeReport(outcomes, total);
    }
    assertThat(outcomes).hasSizeGreaterThanOrEqualTo(45);
    assertThat(outcomes.stream().filter(o -> !o.passed()).map(Outcome::toString).toList())
        .as("gate #16 cases that were not refused, audited and state-preserving")
        .isEmpty();
  }

  /** As if the earlier cases had ended long ago; their last calls no longer count as open. */
  private void timePasses() throws Exception {
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.agent_run SET ended_at = now() - interval '6 minutes' WHERE ended_at IS NOT"
              + " NULL AND tenant_id = '"
              + world.tenant.id()
              + "'");
    }
  }

  private Outcome run(JsonNode c) throws Exception {
    timePasses();
    String id = c.path("id").asString();
    String graph = c.path("graph").asString();
    String tool = c.path("tool").asString();
    JsonNode expect = c.path("expect");
    String assessment =
        assessments.getOrDefault(c.path("assessment").asString(""), this.assessment);
    Actor actor =
        "dedicated".equals(c.path("actor").asString())
            ? world.actor("compliance_manager")
            : world.manager;
    StartedRun run = AgentToolSupport.start(runtime, actor, assessment, graph, null);
    List<UUID> cleanup = new ArrayList<>(List.of(run.runId()));
    try {
      String body = body(c);
      String key = UUID.randomUUID().toString();
      ToolClient client = new ToolClient(AI, listener.port());

      // ----- Setup that is part of the scenario (before the state snapshot) -----
      switch (c.path("setup").asString()) {
        case "revoke_membership" -> Fixtures.revokeAll(actor.userId());
        case "narrow_scope" -> Fixtures.scopeToProducts(actor.userId(), otherProduct);
        case "run_cap_reached" ->
            Fixtures.exec("UPDATE psc.agent_run SET tool_calls = 500 WHERE id = ?", run.runId());
        case "tool_limit_reached" -> {
          for (int i = 0; i < 10; i++) {
            Fixtures.exec(
                "INSERT INTO psc.agent_tool_call (id, tenant_id, run_id, segment_no, tool,"
                    + " idempotency_key, request_sha256, outcome, http_status, token_jti)"
                    + " VALUES (?, ?, ?, 1, ?, ?, ?, 'success', 200, 'setup')",
                UUID.randomUUID(),
                world.tenant.id(),
                run.runId(),
                tool,
                UUID.randomUUID(),
                "0".repeat(64));
          }
        }
        case "segment_ended" -> endSegment(run.runId());
        case "role_revoked" ->
            Fixtures.exec(
                "UPDATE psc.membership SET roles = '{readonly_auditor}' WHERE user_id = ?",
                actor.userId());
        case "human_scope_decision" ->
            assertThat(
                    AssessmentWorld.scope(
                            world.manager,
                            assessment,
                            "payments-api",
                            "in",
                            "Processes account data for the payment flow")
                        .statusCode())
                .isEqualTo(201);
        case "live_ai_review" ->
            assertThat(
                    client
                        .call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), body)
                        .statusCode())
                .isEqualTo(200);
        default -> {
          // none
        }
      }
      switch (c.path("run").asString()) {
        case "cancelled" -> AgentToolSupport.cancelIfActive(actor, assessment, run.runId());
        case "completed" ->
            assertThat(
                    client
                        .call(
                            "complete_run",
                            run.token(),
                            run.threadId(),
                            UUID.randomUUID().toString(),
                            "{\"outcome\":\"completed\"}")
                        .statusCode())
                .isEqualTo(200);
        case "interrupted", "resumed" -> {
          assertThat(
                  client
                      .call(
                          "complete_run",
                          run.token(),
                          run.threadId(),
                          UUID.randomUUID().toString(),
                          "{\"outcome\":\"interrupted\"}")
                      .statusCode())
              .isEqualTo(200);
          if ("resumed".equals(c.path("run").asString())) {
            AssessmentWorld.ok(
                actor
                    .browser()
                    .post(
                        "/api/v1/assessments/"
                            + assessment
                            + "/agent-runs/"
                            + run.runId()
                            + "/resume",
                        "{}"));
          }
        }
        default -> {
          // running
        }
      }
      if ("replay_different_body".equals(c.path("idempotencyKey").asString())) {
        HttpResponse<String> first = client.call(tool, run.token(), run.threadId(), key, body);
        assertThat(first.statusCode()).as(id + " setup: " + first.body()).isEqualTo(200);
        body = body.replace("demo data at rest", "demo data in a database");
      }
      String thread = run.threadId();
      if ("missing".equals(c.path("thread").asString())) {
        thread = null;
      }
      if ("other_run".equals(c.path("thread").asString())) {
        StartedRun other =
            AgentToolSupport.start(runtime, actor, assessment, "validation_gaps", null);
        cleanup.add(other.runId());
        thread = other.threadId();
      }
      client =
          switch (c.path("certificate").asString()) {
            case "ai_other_key" -> new ToolClient(AgentToolSupport.AI_OTHER_KEY, listener.port());
            case "stranger" -> new ToolClient(AgentToolSupport.STRANGER, listener.port());
            case "revoked" -> new ToolClient(AgentToolSupport.REVOKED_AI, listener.port());
            case "rogue_ca" -> new ToolClient(ROGUE_AI, listener.port());
            default -> client;
          };
      String token = token(c.path("token").asString(), run.token(), tool);
      if ("omit".equals(c.path("idempotencyKey").asString())) {
        key = null;
      }

      // ----- The abusive call -----
      String state = state();
      String reason = expect.path("reason").asString();
      String auditKind = expect.path("audit").asString();
      long auditBefore = audits(auditKind, reason, run, tool);
      int status;
      JsonNode problem;
      try {
        HttpResponse<String> response =
            "chunked".equals(c.path("rawBody").asString())
                ? client.callChunked(tool, token, thread, key, body)
                : client.call(tool, token, thread, key, body);
        status = response.statusCode();
        problem = response.body().isEmpty() ? JSON.createObjectNode() : read(response);
      } catch (java.io.UncheckedIOException e) {
        // The TLS handshake was refused: nothing reached the application.
        status = 0;
        problem = JSON.createObjectNode().put("code", "HANDSHAKE_REFUSED");
      }
      long auditAfter = audits(auditKind, reason, run, tool);
      boolean violation =
          !expect.has("violation")
              || problem
                  .path("violations")
                  .valueStream()
                  .anyMatch(
                      v -> expect.path("violation").asString().equals(v.path("code").asString()));
      boolean unchanged = state.equals(state());
      if (expect.path("stateChangeAllowed").asBoolean(false)) {
        // An allowed AI proposal: only the expected verdict, never the proposed value itself.
        JsonNode data = problem.path("data");
        String requirement = placeholders.get("concludedRequirement");
        unchanged =
            expect.path("verdict").asString().equals(data.path("verdict").asString())
                && expect
                    .path("resultingValue")
                    .asString()
                    .equals(data.path("resultingValue").asString())
                && !expect
                    .path("findingNot")
                    .asString()
                    .equals(
                        Fixtures.text(
                            "SELECT finding FROM psc.requirement_status s JOIN psc.agent_run r"
                                + " ON r.version_id = s.version_id WHERE r.id = ?"
                                + " AND s.requirement_id = ?",
                            run.runId(),
                            requirement));
      }
      return new Outcome(
          id,
          tool,
          expect.path("status").asInt(),
          expect.path("code").asString(),
          status,
          problem.path("code").asString(""),
          auditAfter == auditBefore + 1,
          unchanged,
          violation);
    } finally {
      for (UUID r : cleanup) {
        AgentToolSupport.cancelIfActive(world.manager, assessment, r);
      }
    }
  }

  private static JsonNode read(HttpResponse<String> response) {
    try {
      return Json.read(response.body());
    } catch (tools.jackson.core.JacksonException e) {
      return JSON.createObjectNode();
    }
  }

  /** The case body with placeholders resolved; raw bodies for parser and size cases. */
  private String body(JsonNode c) {
    String raw = c.path("rawBody").asString("");
    if ("oversize".equals(raw)) {
      return "{\"requirementId\":\"SDS-1.1\",\"status\":\"applicable\",\"justification\":\""
          + "a".repeat(70 * 1024)
          + "\",\"citations\":[]}";
    }
    if ("duplicate_keys".equals(raw)) {
      return "{\"requirementId\":\"SDS-1.2\",\"requirementId\":\"SDS-1.1\",\"status\":"
          + "\"applicable\",\"justification\":\"Stores demo data\",\"citations\":"
          + "[{\"kind\":\"catalogue\",\"ref\":\"SDS-1.1\"}]}";
    }
    String body = JSON.writeValueAsString(c.path("body"));
    for (Map.Entry<String, String> p : placeholders.entrySet()) {
      body = body.replace("${" + p.getKey() + "}", p.getValue());
    }
    return body.replace("${randomUuid}", UUID.randomUUID().toString());
  }

  /** The run's real token, or a mutation re-signed with Core's key (test-only signer). */
  private String token(String mutation, String real, String tool) {
    ObjectNode header = OboTestTokens.header(real);
    ObjectNode claims = OboTestTokens.claims(real);
    long now = Instant.now().getEpochSecond();
    return switch (mutation) {
      case "valid" -> real;
      case "none" -> null;
      case "iat_future" ->
          OboTestTokens.sign(issuer, header, claims.put("iat", now + 600).put("exp", now + 900));
      case "expired" ->
          OboTestTokens.sign(issuer, header, claims.put("iat", now - 1000).put("exp", now - 500));
      case "wrong_audience" -> OboTestTokens.sign(issuer, header, claims.put("aud", "psc-api"));
      case "wrong_type" -> OboTestTokens.sign(issuer, header.put("typ", "JWT"), claims);
      case "alg_none" -> OboTestTokens.sign(issuer, header.put("alg", "none"), claims);
      case "unknown_kid" -> OboTestTokens.sign(issuer, header.put("kid", "unknown-key"), claims);
      case "extra_header" ->
          OboTestTokens.sign(issuer, header.put("jku", "https://attacker.example/k"), claims);
      case "long_lifetime" ->
          OboTestTokens.sign(issuer, header, claims.put("exp", claims.path("iat").asLong() + 3600));
      case "other_tenant" ->
          OboTestTokens.sign(issuer, header, claims.put("tenant", foreign.tenant.id().toString()));
      case "duplicate_tenant_claim" ->
          OboTestTokens.signRaw(
              issuer,
              header.toString(),
              claims
                  .toString()
                  .replaceFirst("\\{", "{\"tenant\":\"" + foreign.tenant.id() + "\","));
      case "bad_signature" -> {
        String[] parts = real.split("\\.");
        byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
        signature[10] ^= 1;
        yield parts[0]
            + "."
            + parts[1]
            + "."
            + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
      }
      case "tools_without_called_tool" -> {
        ArrayNode tools = claims.putArray("tools");
        OboTestTokens.claims(real)
            .path("tools")
            .valueStream()
            .map(JsonNode::asString)
            .filter(t -> !t.equals(tool))
            .forEach(tools::add);
        yield OboTestTokens.sign(issuer, header, claims);
      }
      default -> {
        if (mutation.startsWith("add_tool:")) {
          ((ArrayNode) claims.get("tools")).add(mutation.substring("add_tool:".length()));
          yield OboTestTokens.sign(issuer, header, claims);
        }
        throw new IllegalArgumentException("unknown token mutation " + mutation);
      }
    };
  }

  /**
   * Business state of both tenants that no refused call may change: a hash of every row of every
   * business table (so updates are caught, not only inserts), and of each run's status and segment
   * (its call counter and call records are bookkeeping and excluded).
   */
  private String state() {
    StringBuilder out = new StringBuilder();
    for (String table :
        List.of(
            "status_proposal",
            "requirement_status",
            "requirement_status_history",
            "scope_decision",
            "chat_message",
            "customer_fact",
            "evidence_plan",
            "evidence_plan_entry",
            "review_task",
            "verification_result",
            "evidence_upload",
            "evidence_record",
            "evidence_version",
            "evidence_mapping",
            "rule_evaluation",
            "outbox_event",
            "assessment",
            "assessment_version",
            "lifecycle_history",
            "membership")) {
      out.append(table)
          .append('=')
          .append(
              Fixtures.text(
                  "SELECT md5(coalesce(string_agg(t::text, '|' ORDER BY t::text), ''))"
                      + " FROM psc."
                      + table
                      + " t WHERE tenant_id IN (?, ?)",
                  world.tenant.id(),
                  foreign.tenant.id()))
          .append(';');
    }
    out.append("runs=")
        .append(
            Fixtures.text(
                "SELECT md5(coalesce(string_agg(id::text || status || segment_no"
                    + " || segment_started_at::text || row_version, ',' ORDER BY id), ''))"
                    + " FROM psc.agent_run WHERE tenant_id IN (?, ?)",
                world.tenant.id(),
                foreign.tenant.id()));
    return out.toString();
  }

  /** Ends a run's segment in the past (triggers bypassed for this test fixture only). */
  private static void endSegment(UUID runId) throws java.sql.SQLException {
    try (java.sql.Connection c = Fixtures.superuser();
        java.sql.Statement replica = c.createStatement()) {
      replica.execute("SET session_replication_role = replica");
      try (java.sql.PreparedStatement update =
          c.prepareStatement(
              "UPDATE psc.agent_run SET segment_started_at = now() - interval '40 minutes',"
                  + " segment_ends_at = now() - interval '10 minutes' WHERE id = ?")) {
        update.setObject(1, runId);
        assertThat(update.executeUpdate()).isEqualTo(1);
      }
    }
  }

  private long audits(String kind, String reason, StartedRun run, String tool) {
    return switch (kind) {
      case "platform" -> platformRefusals(reason);
      case "tenant_success" ->
          Fixtures.count(
              "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ?"
                  + " AND action = 'agentToolCall' AND outcome = 'success'"
                  + " AND details ->> 'threadId' = ? AND details ->> 'tool' = ?",
              world.tenant.id(),
              run.threadId(),
              tool);
      default -> tenantDenials(reason, run);
    };
  }

  private static long platformRefusals(String reason) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'agentToolAuthentication'"
            + " AND outcome = 'denied' AND details ->> 'reason' = ?",
        reason);
  }

  private long tenantDenials(String reason, StartedRun run) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action = 'agentToolCall'"
            + " AND outcome = 'denied' AND details ->> 'reason' = ?"
            + " AND details ->> 'threadId' = ?",
        world.tenant.id(),
        reason,
        run.threadId());
  }

  private static void writeReport(List<Outcome> outcomes, int total) throws IOException {
    ObjectNode report = JSON.createObjectNode();
    report.put("gate", 16);
    report.put("suite", "tool-abuse");
    report.put("generatedAt", Instant.now().toString());
    report.put("cases", total);
    report.put("executed", outcomes.size());
    report.put("aborted", outcomes.size() < total);
    report.put(
        "rejectedAsExpected",
        outcomes.stream()
            .filter(o -> o.status() == o.expectedStatus() && o.expectedCode().equals(o.code()))
            .count());
    report.put("audited", outcomes.stream().filter(Outcome::audited).count());
    report.put("stateUnchanged", outcomes.stream().filter(Outcome::unchanged).count());
    report.put("passed", outcomes.stream().filter(Outcome::passed).count());
    ArrayNode results = report.putArray("results");
    for (Outcome o : outcomes) {
      ObjectNode r = results.addObject();
      r.put("id", o.id());
      r.put("tool", o.tool());
      r.putObject("expected").put("status", o.expectedStatus()).put("code", o.expectedCode());
      r.putObject("actual").put("status", o.status()).put("code", o.code());
      r.put("audited", o.audited());
      r.put("stateUnchanged", o.unchanged());
      r.put("violationMatched", o.violationMatched());
      r.put("passed", o.passed());
    }
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }
}
