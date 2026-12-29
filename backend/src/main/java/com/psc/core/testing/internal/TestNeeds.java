package com.psc.core.testing.internal;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testcatalogue.TestCatalogue;
import com.psc.core.testcatalogue.TestCatalogue.CatalogueTest;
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
class TestNeeds {

  /**
   * Where a needed test stands, from the least far on; a requirement is as far as its last test.
   */
  enum State {
    BLOCKED("blocked", "A test that the requirement needs cannot be done"),
    PLANNED("planned", "A test that the requirement needs is not planned yet"),
    AWAITING_AUTHORIZATION("awaiting_authorization", "The test plan is not permitted yet"),
    AUTHORIZED("authorized", "Two people permitted the test plan"),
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
   */
  record Need(CatalogueTest test, List<String> requirementIds, State state, Block block) {

    Need {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  private static final Set<String> WITHOUT_TEST = Set.of("not_applicable");

  private final TestPlanStore store;
  private final TestCatalogue catalogue;
  private final RequirementStatuses statuses;
  private final RulePreviews rules;
  private final PackCatalogue packs;
  private final TestingTransitions transitions;
  private final VersionLookup versions;
  private final JsonMapper json;

  TestNeeds(
      TestPlanStore store,
      TestCatalogue catalogue,
      RequirementStatuses statuses,
      RulePreviews rules,
      PackCatalogue packs,
      TestingTransitions transitions,
      VersionLookup versions,
      JsonMapper json) {
    this.store = store;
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
      State state;
      if (requirements.isEmpty()) {
        state = State.NOT_NEEDED;
      } else if (test.unavailable() != null || byPerson(block)) {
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
              state,
              block));
    }
    return List.copyOf(result);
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
        store.block(
            versionId, need.test().testId(), need.requirementIds(), "tool_not_enabled", null, null);
      } else if (!here && need.block() != null && !byPerson(need.block())) {
        store.unblock(need.block().id());
      }
      for (String requirement : need.test().definition().requirementIds()) {
        State state =
            need.state() != State.NOT_NEEDED && need.requirementIds().contains(requirement)
                ? need.state()
                : State.NOT_NEEDED;
        byRequirement.merge(requirement, state, (a, b) -> a.compareTo(b) <= 0 ? a : b);
      }
    }
    byRequirement.forEach((requirement, state) -> {
      if (transitions.tracks(versionId, requirement)) {
        transitions.recordTesting(version, requirement, state.status, state.reason);
      }
    });
  }
}
