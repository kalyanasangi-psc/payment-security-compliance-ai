package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import java.net.http.HttpResponse;
import java.nio.file.Files;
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
 * The words an AI may add to the draft of a report (V52, FR-REP-01): no number and no requirement
 * of its own, nothing about other results. Synthetic data only.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportTextTest extends ToolListenerIntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;

  private AssessmentWorld world;
  private ToolClient ai;
  private String assessment;
  private StartedRun run;

  @BeforeAll
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-report-text-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @BeforeEach
  void aReportingRun() {
    assessment = world.createAssessment(world.manager);
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'applicable' WHERE version_id ="
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
        assessment);
    run = AgentToolSupport.start(runtime, world.manager, assessment, "reporting", null);
  }

  @AfterEach
  void endTheRun() {
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
  }

  private HttpResponse<String> call(String tool, Object body) {
    return ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
  }

  private JsonNode basis() {
    HttpResponse<String> response = call("get_report_basis", map());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode data = Json.read(response.body()).path("data");
    AgentToolSupport.assertOutput("get_report_basis", data);
    return data;
  }

  private static long count(JsonNode basis, String name) {
    return basis
        .path("counts")
        .valueStream()
        .filter(c -> c.path("name").asString().equals(name))
        .findFirst()
        .orElseThrow()
        .path("value")
        .asLong();
  }

  private HttpResponse<String> write(String part, String text) {
    return write(basis().path("results").asString(), part, text);
  }

  private HttpResponse<String> write(String results, String part, String text) {
    return call(
        "submit_report_narrative", map("results", results, "sectionId", part, "text", text));
  }

  private JsonNode report(String type) {
    String id =
        AssessmentWorld.created(AssessmentWorld.report(world.manager, assessment, type))
            .path("reportId")
            .asString();
    return ok(world.manager.browser().get("/api/v1/reports/" + id)).at("/content/sections");
  }

  @Test
  void coreCountsAndPutsTheNumbersIn() {
    JsonNode basis = basis();
    long all = count(basis, "requirements");
    assertThat(all)
        .isEqualTo(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status WHERE version_id ="
                    + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
                assessment));
    assertThat(count(basis, "apply") + count(basis, "do_not_apply")).isEqualTo(all);
    String gap = basis.at("/gaps/0/requirementId").asString();
    assertThat(gap).isNotEmpty();

    assertThat(write("next_steps", "Start with " + gap + ".").statusCode()).isEqualTo(200);
    assertThat(write("overview", "An old text.").statusCode()).isEqualTo(200);
    HttpResponse<String> kept = write("overview", "Gaps: {gaps} of {requirements}.");
    assertThat(kept.statusCode()).as(kept.body()).isEqualTo(200);

    JsonNode first = report("compliance_gap_assessment").get(0);
    assertThat(first.path("sectionId").asString()).isEqualTo("platform.ai-text");
    assertThat(first.path("notes").valueStream().map(JsonNode::asString).toList())
        .hasSize(3)
        .element(1)
        .isEqualTo(
            "Written by AI: Gaps: "
                + count(basis, "gaps")
                + " (Gaps) of "
                + all
                + " (Requirements in all).");
    assertThat(first.at("/notes/0").asString()).contains("An AI wrote", "no result");
    assertThat(first.at("/notes/2").asString()).isEqualTo("Written by AI: Start with " + gap + ".");
    // A list of requirements has no summary, so it gets no text either.
    assertThat(report("requirement_applicability_matrix").get(0).path("sectionId").asString())
        .isNotEqualTo("platform.ai-text");
  }

  @Test
  void aNumberOrRequirementOfItsOwnIsRefused() {
    Map<String, String> wrong = new java.util.LinkedHashMap<>();
    for (String number :
        List.of(
            "Open are 7.",
            "Open: \u0667.",
            "Open: \u00bd.",
            "Open: \u4e03.",
            "SDS-99.9 is open.",
            "Fine.\nLimitations")) {
      wrong.put(number, "TEXT_NUMBER_NOT_FROM_DATA");
    }
    for (String joined :
        List.of(
            "{invented} are open.",
            "{gaps are open.",
            "{gaps}{requirements}",
            "{gaps}.{gaps}",
            "SDS-{gaps}.{gaps}",
            "x{gaps}")) {
      wrong.put(joined, "TEXT_COUNT_UNKNOWN");
    }
    for (String judges :
        List.of(
            "Seven are open.",
            "\uff21\uff4c\uff4c are open.",
            "sev\u00e9n are open.",
            "XII gaps are open.",
            "Half of them are open.",
            "{gaps} percent are open.",
            "All requirements are met.",
            "The product complies with the standard.",
            "The controls are effective.",
            "The controls are in place.",
            "{requirements} are satisfied.")) {
      wrong.put(judges, "TEXT_JUDGES");
    }
    wrong.put("{gaps} (already repaired)", "TEXT_LAYOUT");
    wrong.put("Open.          Limitations", "TEXT_LAYOUT");
    wrong.put("See https://example.test/x now.", "TEXT_LINK_OR_MARKUP");
    wrong.forEach((text, code) -> {
      HttpResponse<String> refused = write("overview", text);
      assertThat(refused.statusCode()).as(text + refused.body()).isEqualTo(422);
      assertThat(refused.body()).contains(code);
    });
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.report_text WHERE run_id = ?::uuid", run.runId()))
        .isZero();
  }

  @Test
  void aTextAboutOtherResultsIsNotShown() {
    assertThat(write("overview", "Gaps: {gaps}.").statusCode()).isEqualTo(200);
    ok(
        AssessmentWorld.propose(
            world.manager,
            assessment,
            "SDS-1.1",
            "applicability",
            "not_applicable",
            "The component handles marketing content only and is outside the boundary."));
    assertThat(report("compliance_gap_assessment").get(0).path("sectionId").asString())
        .isNotEqualTo("platform.ai-text");
  }

  @Test
  void aTextAboutWhatWasReadBeforeAChangeIsRefused() {
    String before = basis().path("results").asString();
    ok(
        AssessmentWorld.propose(
            world.manager,
            assessment,
            "SDS-1.1",
            "applicability",
            "not_applicable",
            "The component handles marketing content only and is outside the boundary."));
    HttpResponse<String> late = write(before, "overview", "Gaps: {gaps}.");
    assertThat(late.statusCode()).as(late.body()).isEqualTo(409);
    assertThat(write("overview", "Gaps: {gaps}.").statusCode()).isEqualTo(200);
  }

  @Test
  void aTextIsNeverChanged() {
    assertThat(write("gaps", "Gaps: {gaps}.").statusCode()).isEqualTo(200);
    for (String change :
        List.of("UPDATE psc.report_text SET body = 'x'", "DELETE FROM psc.report_text")) {
      assertThatThrownBy(() -> Fixtures.exec(change + " WHERE run_id = ?::uuid", run.runId()))
          .hasStackTraceContaining("psc:");
    }
  }
}
