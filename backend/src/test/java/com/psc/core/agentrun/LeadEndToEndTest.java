package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI_SUBJECT;
import static com.psc.core.agentrun.AgentToolSupport.STORES;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.orchestration.internal.LeadTicks;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Faults;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.TestCa;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * A led assessment with the real AI service, a simulated model and its checkpoints in PostgreSQL:
 * it survives the loss of the AI worker, and every conclusion gets a second opinion, without
 * anybody doing anything. Needs {@code uv}; never skipped.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = "psc.agent-run.resume-lost-segments=true")
class LeadEndToEndTest extends IntegrationTest {

  private static final String SCRIPT =
      "{\"draft_finding\": {\"proposedStatus\": \"not_satisfied\"}}";
  private static final String VERSION =
      "(SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)";
  private static final AiServiceProcess SERVICE = new AiServiceProcess();

  @DynamicPropertySource
  static void wiring(DynamicPropertyRegistry registry) {
    registry.add("psc.tools.port", () -> String.valueOf(SERVICE.toolPort));
    registry.add("psc.tools.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.tools.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.key-store", () -> STORES.resolve("server.p12").toString());
    registry.add("psc.tools.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.subject", () -> AI_SUBJECT);
    registry.add("psc.agent-runtime.url", SERVICE::url);
    registry.add("psc.agent-runtime.key-store", () -> SERVICE.coreKeyStore.toString());
    registry.add("psc.agent-runtime.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.agent-runtime.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.agent-runtime.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.agent-runtime.certificate-thumbprint", () -> SERVICE.thumbprint);
    SERVICE.registerOboKeys(registry);
  }

  @BeforeAll
  void checkpointDatabase() throws Exception {
    SERVICE.useCheckpointDatabase();
  }

  @AfterEach
  void stopService() {
    SERVICE.stop();
  }

  @AfterAll
  void cleanUp() {
    SERVICE.close();
  }

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private AgentRunExpiry expiry;
  @Autowired private ApplicationContext core;

  @Test
  void itGoesOnAfterTheLossOfTheWorkerAndChecksItsOwnConclusions() throws Exception {
    SERVICE.start("scripted", SCRIPT);
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createTempDirectory("psc-lead-e2e"), "sds-1");
    String assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    AssessmentWorld.created(
        AssessmentWorld.scope(
            world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It stores the data"));
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'applicable' WHERE version_id = "
            + VERSION,
        assessment);
    AgentEvidence.readable(
        intake,
        world.tenant.id(),
        world.owner,
        assessment,
        "{\"format\":\"text\",\"units\":[{\"name\":\"a.txt\",\"format\":\"text\",\"content\":"
            + "\"The demo key review was not performed.\"}]}",
        "SDS-1.1");
    Fixtures.asBefore(
        "UPDATE psc.assessment_version SET lifecycle_state = 'validation'"
            + " WHERE assessment_id = ?::uuid",
        assessment);
    ok(
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + assessment + "/ai-lead", "{\"led\":true}"));

    // The worker is killed while Core is still writing down its conclusion on SDS-1.1.
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessment);
    Faults.Held held =
        Faults.hold(
            "INSERT INTO psc.review_task (id, tenant_id, assessment_id, version_id, product_id,"
                + " kind, subject_type, subject_ref, status, due_at, expires_at)"
                + " SELECT gen_random_uuid(), v.tenant_id, v.assessment_id, v.id, a.product_id,"
                + " 'finding_acceptance', 'requirement', 'SDS-1.1', 'open',"
                + " now() + interval '1 day', now() + interval '2 days'"
                + " FROM psc.assessment_version v JOIN psc.assessment a ON a.id = v.assessment_id"
                + " WHERE v.id = ?::uuid",
            version);
    try {
      assertThat(LeadTicks.look(core, assessment)).isEqualTo("ai_working");
      Faults.awaitLockWaiter("psc_app", Duration.ofSeconds(60));
      SERVICE.kill();
    } finally {
      held.close();
    }
    Thread.sleep(1000);
    Fixtures.asBefore(
        "UPDATE psc.agent_run SET segment_started_at = now() - interval '2 minutes',"
            + " segment_ends_at = now() - interval '1 minute' WHERE assessment_id = ?::uuid",
        assessment);
    expiry.expire();

    // The service is back; nobody resumes anything by hand.
    SERVICE.start("scripted", SCRIPT);
    Fixtures.asBefore(
        "UPDATE psc.agent_run_pending_cancel SET next_attempt_at = now() - interval '1 second'"
            + " WHERE run_id IN (SELECT id FROM psc.agent_run WHERE assessment_id = ?::uuid)",
        assessment);
    expiry.expire();
    Instant deadline = Instant.now().plus(Duration.ofSeconds(120));
    String waiting = LeadTicks.look(core, assessment);
    while (Set.of("ai_working", "retrying", "ai_unavailable").contains(waiting)
        && Instant.now().isBefore(deadline)) {
      Thread.sleep(200);
      waiting = LeadTicks.look(core, assessment);
    }
    assertThat(waiting)
        .as(
            "%s, %s, %s%n%s",
            LeadTicks.state(assessment),
            world.manager.browser().get("/api/v1/assessments/" + assessment + "/ai-lead").body(),
            runs(assessment),
            SERVICE.output())
        .isEqualTo("reviews");
    assertThat(LeadTicks.state(assessment)).as(runs(assessment)).isEqualTo("verification");
    assertThat(runs(assessment))
        .contains("validation_gaps completed")
        .contains("verification completed");
    // One draft for each requirement, although the work on the first was interrupted.
    assertThat(
            Fixtures.text(
                "SELECT string_agg(requirement_id || ' ' || n, ', ' ORDER BY requirement_id) FROM"
                    + " (SELECT requirement_id, count(*) AS n FROM psc.status_proposal"
                    + " WHERE source = 'ai' AND dimension = 'finding' AND version_id = "
                    + VERSION
                    + " GROUP BY requirement_id) p",
                assessment))
        .isEqualTo("SDS-1.1 1, SDS-1.2 1");
    // The conclusion has one second opinion; it still waits for a person.
    assertThat(
            Fixtures.text(
                "SELECT string_agg(requirement_id, ',') FROM psc.verification_result"
                    + " WHERE version_id = "
                    + VERSION,
                assessment))
        .isEqualTo("SDS-1.1");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status WHERE finding = 'not_satisfied'"
                    + " AND version_id = "
                    + VERSION,
                assessment))
        .isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.review_task WHERE assessment_id = ?::uuid"
                    + " AND kind = 'finding_acceptance' AND status IN ('open', 'assigned')",
                assessment))
        .isOne();
  }

  /**
   * Exit criterion 10 of milestone P3: a document of an invented company, and then only decisions
   * of people until the draft of the report is there. Nobody starts a run, takes a step that has no
   * choice in it, asks for evidence or makes the report.
   */
  @Test
  void fromADocumentToTheDraftOfTheReportPeopleOnlyDecide() throws Exception {
    SERVICE.start("scripted", SCRIPT);
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createTempDirectory("psc-lead-whole"), "sds-1");
    String assessment = world.createAssessment(world.manager);
    AgentEvidence.readable(
        intake,
        world.tenant.id(),
        world.owner,
        assessment,
        "{\"format\":\"text\",\"units\":[{\"name\":\"a.txt\",\"format\":\"text\",\"content\":"
            + "\"stores demo data: yes\\nmanages keys: yes\\n"
            + "The demo key review was not performed.\"}]}",
        "SDS-1.1",
        "SDS-1.2");
    // Only people name a system that belongs to it.
    AssessmentWorld.created(
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + assessment + "/chat/messages",
                "{\"text\":\"" + AssessmentWorld.COMPONENT + " stores demo data: yes\"}"));
    ok(
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + assessment + "/ai-lead", "{\"led\":true}"));

    List<String> decisions = new ArrayList<>();
    Instant deadline = Instant.now().plus(Duration.ofSeconds(240));
    String waiting = LeadTicks.look(core, assessment);
    while (!"final_review".equals(waiting) && Instant.now().isBefore(deadline)) {
      if (Set.of("ai_working", "retrying", "ai_unavailable").contains(waiting)) {
        Thread.sleep(200);
      } else if (!decide(world, assessment, waiting, decisions)) {
        break; // nobody can decide anything: a mistake
      }
      waiting = LeadTicks.look(core, assessment);
    }
    String story =
        LeadTicks.state(assessment)
            + ", "
            + world.manager.browser().get("/api/v1/assessments/" + assessment + "/ai-lead").body()
            + "\n"
            + String.join("\n", decisions)
            + "\n"
            + runs(assessment);
    assertThat(waiting).as(story).isEqualTo("final_review");

    for (String graph :
        List.of(
            "discovery",
            "scoping_applicability",
            "planning_collection",
            "validation_gaps",
            "verification",
            "reporting")) {
      assertThat(runs(assessment)).as(story).contains(graph + " completed");
    }
    // Every requirement has a result that a person accepted, and its second opinion.
    assertThat(
            Fixtures.text(
                "SELECT string_agg(requirement_id || ' ' || finding, ', ' ORDER BY requirement_id)"
                    + " FROM psc.requirement_status WHERE version_id = "
                    + VERSION,
                assessment))
        .as(story)
        .isEqualTo("SDS-1.1 not_satisfied, SDS-1.2 not_satisfied");
    assertThat(
            Fixtures.count(
                "SELECT count(DISTINCT requirement_id) FROM psc.verification_result"
                    + " WHERE version_id = "
                    + VERSION,
                assessment))
        .as(story)
        .isEqualTo(2);
    assertThat(
            Fixtures.text(
                "SELECT report_type || ' ' || (content::text LIKE '%Written by an AI%')"
                    + " || ' ' || (content::text LIKE '%Gaps are recorded: 2 (Gaps).%')"
                    + " FROM psc.report WHERE assessment_id = ?::uuid",
                assessment))
        .as(story)
        .isEqualTo("compliance_gap_assessment true true");
    assertThat(
            Fixtures.count(
                "SELECT count(DISTINCT part) FROM psc.report_text WHERE version_id = " + VERSION,
                assessment))
        .as(story)
        .isEqualTo(3);
  }

  /** What people decide at this point; false if there is nothing. */
  private static boolean decide(
      AssessmentWorld world, String assessment, String waiting, List<String> decisions) {
    String base = "/api/v1/assessments/" + assessment;
    String state = LeadTicks.state(assessment);
    if ("discovery".equals(waiting)) {
      // They say whether what the AI read is right, and then that the profile is complete.
      JsonNode facts = ok(world.manager.browser().get(base + "/facts"));
      confirm(world, assessment, null, facts.path("environment"), decisions);
      for (JsonNode c : facts.path("components")) {
        confirm(world, assessment, c.path("component").asString(), c.path("facts"), decisions);
      }
      AssessmentWorld.move(world.manager, assessment, "profile_confirmation");
      decisions.add("profile complete");
      return true;
    }
    if ("gaps_open".equals(waiting)) {
      AssessmentWorld.move(world.manager, assessment, "reporting");
      decisions.add("report with open gaps");
      return true;
    }
    String unconfirmed =
        Fixtures.text(
            "SELECT coalesce((SELECT component_ref FROM psc.scope_decision WHERE version_id = "
                + VERSION
                + " ORDER BY created_at DESC LIMIT 1), '-')",
            assessment);
    if ("conditions".equals(waiting) && "scope_review".equals(state) && !"-".equals(unconfirmed)) {
      AssessmentWorld.created(
          AssessmentWorld.scope(world.manager, assessment, unconfirmed, "in", "It stores data"));
      decisions.add("in scope: " + unconfirmed);
      return true;
    }
    String review =
        Fixtures.text(
            "SELECT coalesce((SELECT kind || ' ' || id FROM psc.review_task WHERE assessment_id ="
                + " ?::uuid AND status IN ('open', 'assigned') ORDER BY created_at LIMIT 1), '-')",
            assessment);
    if (!"-".equals(review)) {
      String kind = review.split(" ")[0];
      HttpResponse<String> decided =
          AssessmentWorld.decide(
              "profile_confirmation".equals(kind) ? world.owner : world.assessor,
              review.split(" ")[1],
              "approve");
      decisions.add(state + ": " + kind + " " + decided.statusCode() + " " + decided.body());
      return decided.statusCode() == 200;
    }
    decisions.add(state + ": waits for " + waiting);
    return false;
  }

  private static void confirm(
      AssessmentWorld world,
      String assessment,
      String component,
      JsonNode facts,
      List<String> decisions) {
    for (JsonNode f : facts) {
      if ("to_confirm".equals(f.path("state").asString())) {
        String fact = f.path("fact").asString();
        Object value = f.at("/candidates/0/value").asBoolean();
        AssessmentWorld.created(
            AssessmentWorld.fact(world.manager, assessment, fact, component, value));
        decisions.add("confirmed " + fact + " of " + component + ": " + value);
      }
    }
  }

  private static String runs(String assessment) {
    return Fixtures.text(
        "SELECT coalesce(string_agg(concat_ws(' ', graph, status, 'segment', segment_no,"
            + " tool_calls), ' | ' ORDER BY created_at), '-') FROM psc.agent_run"
            + " WHERE assessment_id = ?::uuid",
        assessment);
  }
}
