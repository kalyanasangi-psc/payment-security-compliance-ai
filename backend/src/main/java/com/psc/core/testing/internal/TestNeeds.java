package com.psc.core.testing.internal;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testcatalogue.TestCatalogue;
import com.psc.core.testcatalogue.TestCatalogue.CatalogueTest;
import com.psc.core.testing.RequiredTests;
import com.psc.core.testing.internal.persistence.TestJobStore;
import com.psc.core.testing.internal.persistence.TestJobStore.Job;
import com.psc.core.testing.internal.persistence.TestPlanStore;
import com.psc.core.testing.internal.persistence.TestPlanStore.Authorization;
import com.psc.core.testing.internal.persistence.TestPlanStore.Block;
import com.psc.core.testing.internal.persistence.TestPlanStore.Plan;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.TestingTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Which tests an assessment needs and where each stands. The pack says which; a requirement that
 * does not apply, or whose rules say that no test is needed, needs none. Everything else stays
 * needed, also when the facts to decide it are missing.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TestNeeds implements RequiredTests {

  /**
   * Where a needed test stands, from the least far on; a requirement is as far as its last test.
   */
  enum State {
    BLOCKED("blocked", "A test that the requirement needs cannot be done"),
    PLANNED("planned", "A test that the requirement needs is not planned yet"),
    AWAITING_AUTHORIZATION("awaiting_authorization", "The test plan is not permitted yet"),
    AUTHORIZED("authorized", "Two people permitted the test plan"),
    RUNNING("running", "A test that the requirement needs is running"),
    PENDING_RESULTS("pending_results", "The result of a test is being checked"),
    COMPLETED("completed", "Every test that the requirement needs was done"),
    NOT_NEEDED("not_required", "No test is needed");

    private final String status;
    private final String reason;

    State(String status, String reason) {
      this.status = status;
      this.reason = reason;
    }

    String api() {
      return this == NOT_NEEDED ? "not_needed" : status;
    }
  }

  /**
   * @param requirementIds those that need the test; the pack's when none does
   * @param done those of them whose evidence the result of the last complete run is
   * @param state of the test for the others, or completed if there are none
   */
  record Need(
      CatalogueTest test, List<String> requirementIds, Set<String> done, State state, Block block) {

    Need {
      requirementIds = List.copyOf(requirementIds);
      done = Set.copyOf(done);
    }

    State stateFor(String requirementId) {
      if (state == State.NOT_NEEDED || !requirementIds.contains(requirementId)) {
        return State.NOT_NEEDED;
      }
      return done.contains(requirementId) ? State.COMPLETED : state;
    }

    List<String> open() {
      return requirementIds.stream().filter(r -> !done.contains(r)).toList();
    }
  }

  private static final Set<String> WITHOUT_TEST = Set.of("not_applicable");

  private final TestPlanStore store;
  private final TestJobStore jobs;
  private final TestCatalogue catalogue;
  private final RequirementStatuses statuses;
  private final RulePreviews rules;
  private final PackCatalogue packs;
  private final TestingTransitions transitions;
  private final VersionLookup versions;
  private final JsonMapper json;

  TestNeeds(
      TestPlanStore store,
      TestJobStore jobs,
      TestCatalogue catalogue,
      RequirementStatuses statuses,
      RulePreviews rules,
      PackCatalogue packs,
      TestingTransitions transitions,
      VersionLookup versions,
      JsonMapper json) {
    this.store = store;
    this.jobs = jobs;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.rules = rules;
    this.packs = packs;
    this.transitions = transitions;
    this.versions = versions;
    this.json = json;
  }

  PlanContent content(Plan plan) {
    return read(plan.content());
  }

  PlanContent read(String content) {
    return json.readValue(content, PlanContent.class);
  }

  @Override
  public List<RequiredTest> of(VersionContext version, String requirementId) {
    List<CatalogueTest> tests =
        catalogue.tests(version.packVersionId()).stream()
            .filter(t -> t.definition().requirementIds().contains(requirementId))
            .toList();
    if (tests.isEmpty()) {
      return List.of();
    }
    String applicability =
        statuses.export(version.versionId(), version.versionNo()).stream()
            .filter(s -> requirementId.equals(s.get("requirementId")))
            .map(s -> String.valueOf(s.get("applicability")))
            .findFirst()
            .orElse(null);
    boolean needed = needsTest(version, requirementId, applicability);
    return tests.stream()
        .map(t ->
            new RequiredTest(
                t.testId(),
                t.definition().objective(),
                t.definition().methodology(),
                needed,
                t.unavailable() == null))
        .toList();
  }

  @Override
  public List<StatedTest> all(VersionContext version) {
    PlanContent plan = store.planOf(version.versionId()).map(this::content).orElse(null);
    return of(version).stream()
        .map(n ->
            new StatedTest(
                n.test().testId(), n.requirementIds(), n.state().api(), attributes(n, plan)))
        .toList();
  }

  /** The 14 attributes of FR-STP-02, always all of them and in this order. */
  static List<Attribute> attributes(Need need, PlanContent plan) {
    var d = need.test().definition();
    var c = d.conditions();
    boolean inPlan = plan != null && plan.contains(d.testId());
    return List.of(
        new Attribute("objective", List.of(d.objective())),
        new Attribute("targets", inPlan ? plan.targets() : List.of()),
        new Attribute("methodology", List.of(d.methodology())),
        new Attribute("frequency", List.of(d.frequency())),
        new Attribute(
            "tools", need.test().tool() == null ? d.tools() : List.of(need.test().tool().name())),
        new Attribute("network_perspective", List.of(c.networkPerspective())),
        new Attribute("credentials", List.of(c.credentials())),
        new Attribute("prerequisites", c.prerequisites()),
        new Attribute("automation_feasibility", List.of(c.automationFeasibility())),
        new Attribute("tester_qualifications", c.testerQualifications()),
        // Reports of others are not compared with the need yet (FR-STP-03), which the text says.
        new Attribute(
            "existing_coverage",
            need.done().isEmpty()
                ? List.of("none_by_platform")
                : need.done().stream().sorted().toList()),
        new Attribute("authorization", c.approvals()),
        new Attribute("laboratory_involvement", List.of(c.laboratoryInvolvement())),
        new Attribute("retesting", List.of(c.retesting())));
  }

  /** Every test of the pack, in its order. */
  List<Need> of(VersionContext version) {
    Map<String, String> applicability = new HashMap<>();
    for (Map<String, Object> s : statuses.export(version.versionId(), version.versionNo())) {
      applicability.put(
          String.valueOf(s.get("requirementId")), String.valueOf(s.get("applicability")));
    }
    Map<String, Block> blocks =
        store.blocks(version.versionId()).stream()
            .collect(Collectors.toMap(Block::testId, Function.identity()));
    Optional<Plan> plan = store.planOf(version.versionId());
    PlanContent planned = plan.map(this::content).orElse(null);
    boolean permitted =
        plan.flatMap(p -> store.latestAuthorization(p.id())).filter(TestNeeds::permits).isPresent();
    Map<String, State> live = new HashMap<>();
    Map<String, Set<String>> covered = new HashMap<>();
    for (Job job : jobs.counting(version.versionId())) {
      if (job.live()) {
        live.put(job.testId(), state(job));
      } else {
        covered.put(job.testId(), jobs.covered(job.id()));
      }
    }
    Map<String, Boolean> needed = new HashMap<>();
    List<Need> result = new ArrayList<>();
    for (CatalogueTest test : catalogue.tests(version.packVersionId())) {
      List<String> requirements =
          test.definition().requirementIds().stream()
              .filter(r ->
                  needed.computeIfAbsent(r, id -> needsTest(version, id, applicability.get(id))))
              .sorted()
              .toList();
      Block block = blocks.get(test.testId());
      Set<String> done =
          byPerson(block)
              ? Set.of()
              : requirements.stream()
                  .filter(covered.getOrDefault(test.testId(), Set.of())::contains)
                  .collect(Collectors.toSet());
      State state;
      if (requirements.isEmpty()) {
        state = State.NOT_NEEDED;
      } else if (byPerson(block)) {
        state = State.BLOCKED;
      } else if (done.containsAll(requirements)) {
        state = State.COMPLETED; // also if its tool is gone by now
      } else if (live.containsKey(test.testId())) {
        state = live.get(test.testId());
      } else if (test.unavailable() != null) {
        state = State.BLOCKED;
      } else if (planned == null || !planned.contains(test.testId())) {
        state = State.PLANNED;
      } else {
        state = permitted ? State.AUTHORIZED : State.AWAITING_AUTHORIZATION;
      }
      result.add(
          new Need(
              test,
              requirements.isEmpty() ? test.definition().requirementIds() : requirements,
              done,
              state,
              block));
    }
    return List.copyOf(result);
  }

  /** Of a live run. One that is done stays done, also if its permission ended later. */
  private static State state(Job job) {
    return "checking".equals(job.status()) ? State.PENDING_RESULTS : State.RUNNING;
  }

  static boolean permits(Authorization a) {
    return "approved".equals(a.status()) && !a.expired();
  }

  static boolean byPerson(Block block) {
    return block != null && !"tool_not_enabled".equals(block.code());
  }

  private boolean needsTest(VersionContext version, String requirementId, String applicability) {
    if (applicability == null) {
      return true; // the pack asks for it and nothing says otherwise
    }
    if ("not_applicable".equals(applicability)) {
      return false;
    }
    List<RulePreviews.Preview> said =
        rules.preview(version, requirementId, Set.of("test_requirement"));
    return said.isEmpty() || !said.stream().allMatch(p -> WITHOUT_TEST.contains(p.result()));
  }

  void refresh(UUID versionId) {
    VersionContext version = versions.byId(versionId).orElseThrow(ApiException::notFound);
    if (version.immutable()) {
      return;
    }
    PackCatalogue.PackVersion pack = packs.version(version.packVersionId()).orElseThrow();
    if ("withdrawn".equals(pack.state()) || !packs.entitled(pack.packId())) {
      // The rules cannot be asked any more. The states stay as they are; nothing counts as done.
      return;
    }
    versions.lockShared(versionId);
    store.lockStates(versionId);
    List<Need> needs = of(version);
    // By requirement id: every writer of several statuses locks them in this order.
    Map<String, State> byRequirement = new TreeMap<>();
    for (Need need : needs) {
      boolean here = need.state() == State.BLOCKED && !byPerson(need.block());
      if (here && need.block() == null) {
        store.block(versionId, need.test().testId(), need.open(), "tool_not_enabled", null, null);
      } else if (!here && need.block() != null && !byPerson(need.block())) {
        store.unblock(need.block().id());
      }
      for (String requirement : need.test().definition().requirementIds()) {
        byRequirement.merge(
            requirement, need.stateFor(requirement), (a, b) -> a.compareTo(b) <= 0 ? a : b);
      }
    }
    byRequirement.forEach((requirement, state) -> {
      if (transitions.tracks(versionId, requirement)) {
        if (state == State.COMPLETED) {
          // Every test counted here was done after its last block. Completing directly from
          // blocked is refused (G10), so the end of the block is recorded first.
          transitions.recordTestingUnblocked(version, requirement);
        }
        transitions.recordTesting(version, requirement, state.status, state.reason);
      }
    });
  }
}
