package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.fact;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The AI and the scope categories of a pack (backlog item A1, ADR-0033 amendment 6): Core takes the
 * category from the pinned pack, or refuses; a run of an earlier graph version ends instead of
 * hanging. Synthetic data only.
 */
// Release gate 16 (tool abuse) evidence.
@ReleaseGate(16)
class AiScopeCategoriesTest extends ToolListenerIntegrationTest {

  private static final String PART = "component.stores_demo_data";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private ToolClient ai;
  private String assessment;
  private StartedRun run;

  @BeforeEach
  void theAiService() {
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @AfterEach
  void endTheRun() {
    runtime.recover();
    if (run != null) {
      AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    }
  }

  /** An assessment whose pack declares these categories, a part inside and one outside, a run. */
  private void world(Consumer<ArrayNode> categories) throws Exception {
    world =
        new AssessmentWorld(
            port,
            artifacts,
            "sds-1",
            p ->
                PackFixtures.edit(
                    PackFixtures.firstChapter(p),
                    "manifest.json",
                    m -> {
                      ObjectNode contents = (ObjectNode) m.path("contents");
                      ArrayNode all = (ArrayNode) contents.path("scopeCategories");
                      categories.accept(all);
                      if (all.isEmpty()) {
                        contents.remove("scopeCategories");
                      }
                      return m;
                    }));
    assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    created(fact(world.manager, assessment, PART, "shop", true));
    created(fact(world.manager, assessment, PART, "wiki", false));
    start();
  }

  private void start() {
    run = AgentToolSupport.start(runtime, world.manager, assessment, "scoping_applicability", null);
  }

  private static ObjectNode label(String text) {
    return tools.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("en", text);
  }

  /** As the first sample pack declared them up to version 0.7.0. */
  private static void earlier(ArrayNode categories) {
    categories.remove(2);
    ((ObjectNode) categories.get(0)).remove("defaultFor");
  }

  private static Map<String, Object> proposal(String component, String decision) {
    return map(
        "componentRef",
        component,
        "decision",
        decision,
        "justification",
        "The confirmed answers about the component lead to this result of the rule.",
        "citations",
        List.of(map("kind", "catalogue", "ref", "SDS-1.1")));
  }

  private HttpResponse<String> call(String tool, String key, Object body) {
    return ai.call(tool, run.token(), run.threadId(), key, json(body));
  }

  private HttpResponse<String> scope(String component, String decision) {
    return call(
        "propose_scope_decision", UUID.randomUUID().toString(), proposal(component, decision));
  }

  private String stored(String component) {
    return Fixtures.text(
        "SELECT coalesce(s.category, 'none') || ':' || s.decision || ':' || s.approval_state"
            + " FROM psc.scope_decision s JOIN psc.assessment_version v ON v.id = s.version_id"
            + " WHERE v.assessment_id = ?::uuid AND s.component_ref = ?"
            + " AND s.approval_state <> 'superseded'",
        assessment,
        component);
  }

  private long decided() {
    return Fixtures.count(
        "SELECT count(*) FROM psc.scope_decision WHERE tenant_id = ?", world.tenant.id());
  }

  private long rows() {
    return Fixtures.count(
        "SELECT (SELECT count(*) FROM psc.scope_decision WHERE tenant_id = ?)"
            + " + (SELECT count(*) FROM psc.review_task WHERE tenant_id = ?)",
        world.tenant.id(),
        world.tenant.id());
  }

  private void allowed(String component, String decision, String expected) {
    HttpResponse<String> answer = scope(component, decision);
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
    assertThat(stored(component)).isEqualTo(expected);
  }

  private void undecided(String component, String decision) {
    long before = rows();
    HttpResponse<String> answer = scope(component, decision);
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(422);
    assertThat(answer.body()).contains("SCOPE_CATEGORY_NO_DEFAULT");
    assertThat(rows()).isEqualTo(before);
  }

  @Test
  void thePackSaysWhichCategoryAProposalGets() throws Exception {
    world(c -> {});
    allowed("shop", "in", "core:in:not_required");
    // An exclusion still waits for a second person, who is not the one the run belongs to.
    allowed("wiki", "out", "outside:out:pending");
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'scope_approval' AND status = 'open'",
            assessment);
    assertThat(AssessmentWorld.decide(world.manager, review, "approve").statusCode())
        .isIn(403, 404);
  }

  @Test
  void aPackWithoutCategoriesGetsProposalsWithoutOne() throws Exception {
    world(ArrayNode::removeAll);
    allowed("shop", "in", "none:in:not_required");
    allowed("wiki", "out", "none:out:pending");
  }

  @Test
  void anEarlierPackVersionTakesTheOnlyFittingOneAndLeavesExclusionsToPeople() throws Exception {
    world(AiScopeCategoriesTest::earlier);
    allowed("shop", "in", "core:in:not_required");
    undecided("wiki", "out");
    created(
        AssessmentWorld.scope(
            world.manager,
            assessment,
            "wiki",
            "out",
            "The component handles marketing content only, outside the documented boundary."));
    assertThat(stored("wiki")).isEqualTo("none:out:pending");
  }

  @Test
  void theFirstOneIsNeverTakenWhereSeveralFit() throws Exception {
    world(c -> {
      ((ObjectNode) c.get(0)).remove("defaultFor");
      ((ObjectNode) c.get(2)).remove("defaultFor");
      c.add(
          ((ObjectNode) c.get(0).deepCopy())
              .put("categoryId", "second")
              .set("label", label("Second system")));
      c.add(
          ((ObjectNode) c.get(2).deepCopy())
              .put("categoryId", "far")
              .set("label", label("Far away")));
    });
    undecided("shop", "in");
    undecided("wiki", "out");
  }

  @Test
  void theAiCannotNameACategory() throws Exception {
    world(c -> {});
    long before = rows();
    for (String category : new String[] {"core", "cde", "out_of_scope_candidate"}) {
      Map<String, Object> old = proposal("shop", "in");
      old.put("category", category);
      HttpResponse<String> answer =
          call("propose_scope_decision", UUID.randomUUID().toString(), old);
      assertThat(answer.statusCode()).as(answer.body()).isIn(400, 422);
      assertThat(answer.body()).contains("additionalProperties");
    }
    assertThat(rows()).isEqualTo(before);
    // The run goes on, and the same call twice leaves one decision.
    String key = UUID.randomUUID().toString();
    HttpResponse<String> first = call("propose_scope_decision", key, proposal("wiki", "out"));
    HttpResponse<String> again = call("propose_scope_decision", key, proposal("wiki", "out"));
    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
    assertThat(Json.read(again.body())).isEqualTo(Json.read(first.body()));
    assertThat(rows()).isEqualTo(before + 2);
  }

  // ---------- Runs of the graph version before ----------

  private String path(String rest) {
    return "/api/v1/assessments/" + assessment + "/agent-runs/" + run.runId() + rest;
  }

  /** Pauses the run and makes it one that the program before this one had started. */
  private void pausedBeforeTheUpdate() {
    HttpResponse<String> paused =
        call("complete_run", UUID.randomUUID().toString(), map("outcome", "interrupted"));
    assertThat(paused.statusCode()).as(paused.body()).isEqualTo(200);
    Fixtures.exec("ALTER TABLE psc.agent_run DISABLE TRIGGER USER");
    try {
      Fixtures.exec("UPDATE psc.agent_run SET graph_version = '0.3.0' WHERE id = ?", run.runId());
    } finally {
      Fixtures.exec("ALTER TABLE psc.agent_run ENABLE TRIGGER USER");
    }
  }

  private void endsWithItsReason() {
    UUID key = UUID.randomUUID();
    for (int i = 0; i < 2; i++) { // the second is the same request again
      HttpResponse<String> answer = world.manager.browser().post(path("/resume"), "{}", key, true);
      assertThat(answer.statusCode()).as(answer.body()).isEqualTo(409);
      assertThat(Json.read(answer.body()).path("code").asString())
          .isEqualTo("GRAPH_VERSION_CHANGED");
    }
    JsonNode ended = ok(world.manager.browser().get(path("")));
    assertThat(ended.path("status").asString()).isEqualTo("failed");
    assertThat(ended.path("endedAt").isNull()).isFalse();
    // The AI service was told to forget the thread and nothing is owed to it any more.
    UUID thread = UUID.fromString(run.threadId());
    assertThat(runtime.resumed(thread)).isEmpty();
    assertThat(runtime.cancelled(thread)).isTrue();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id = ?", run.runId()))
        .isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action = 'resumeAgentRun' AND outcome = 'failure'"
                    + " AND details->>'reason' = 'graph_version_changed'",
                run.runId().toString()))
        .isEqualTo(1);
    assertThat(scope("shop", "in").statusCode()).isIn(401, 403);
  }

  @Test
  void aRunPausedBeforeAProposalEndsAndANewOneProposes() throws Exception {
    world(c -> {});
    pausedBeforeTheUpdate();
    endsWithItsReason();
    assertThat(decided()).isZero();
    start();
    allowed("wiki", "out", "outside:out:pending");
  }

  @Test
  void aRunPausedAfterAProposalKeepsItAndItsReview() throws Exception {
    world(c -> {});
    allowed("wiki", "out", "outside:out:pending");
    long before = rows();
    pausedBeforeTheUpdate();
    endsWithItsReason();
    assertThat(stored("wiki")).isEqualTo("outside:out:pending");
    start();
    // The new run is told that the component is decided, and a second proposal is not added.
    JsonNode page =
        Json.read(call("get_customer_facts", UUID.randomUUID().toString(), map()).body());
    assertThat(page.toString()).contains("wiki");
    assertThat(rows()).isEqualTo(before);
    // What waited for a second person still does, and that person can still decide.
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'scope_approval' AND status = 'open'",
            assessment);
    // The AI brings no evidence, and without any nobody can approve the exclusion (FR-SCOPE-02).
    assertThat(AssessmentWorld.decide(world.assessor, review, "approve").body())
        .contains("SCOPE_EVIDENCE_MISSING");
    world.support(assessment, review);
    assertThat(AssessmentWorld.decide(world.assessor, review, "approve").statusCode())
        .isEqualTo(200);
  }

  @Test
  void anEndedRunCanStillNotBeResumed() throws Exception {
    world(c -> {});
    pausedBeforeTheUpdate();
    endsWithItsReason();
    HttpResponse<String> later = world.manager.browser().post(path("/resume"), "{}");
    assertThat(later.statusCode()).isEqualTo(409);
    assertThat(later.body()).contains("RUN_NOT_INTERRUPTED");
  }
}
