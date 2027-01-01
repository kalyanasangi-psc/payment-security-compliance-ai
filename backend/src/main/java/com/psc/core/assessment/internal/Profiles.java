package com.psc.core.assessment.internal;

import com.psc.core.architecture.Architectures;
import com.psc.core.architecture.Architectures.Confirmed;
import com.psc.core.architecture.Architectures.Difference;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.assessment.internal.persistence.ProfileStore;
import com.psc.core.assessment.internal.persistence.ProfileStore.Profile;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.RequirementStatuses;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What an assessment rests on: one confirmed architecture version and the confirmed facts about the
 * environment (FR-ARCH-05). When they change, this names the decisions the change concerns
 * (FR-ARCH-06), and a second person confirms each again before the assessment goes on (FR-CONT-03).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class Profiles {

  static final String SCOPE_DECISION = "scope_decision";
  static final String REQUIREMENT = "requirement";

  /**
   * What would change if the profile were brought up to date.
   *
   * @param facts names of facts that are new, gone or different
   * @param components those the difference between the architecture versions concerns
   * @param decisions scope decisions to confirm again
   * @param requirements requirements that the change concerns, decided or not
   */
  record Impact(
      Confirmed pinned,
      Confirmed latest,
      List<String> facts,
      List<String> components,
      List<ScopeRow> decisions,
      List<String> requirements) {

    Impact {
      facts = List.copyOf(facts);
      components = List.copyOf(components);
      decisions = List.copyOf(decisions);
      requirements = List.copyOf(requirements);
    }

    boolean current() {
      return facts.isEmpty()
          && (latest == null
              || pinned != null
                  && pinned.architectureVersionId().equals(latest.architectureVersionId()));
    }
  }

  private final ProfileStore store;
  private final AssessmentStore assessments;
  private final Architectures architectures;
  private final CustomerFacts customer;
  private final PackCatalogue packs;
  private final RequirementStatuses statuses;
  private final ReviewTasks reviews;

  Profiles(
      ProfileStore store,
      AssessmentStore assessments,
      Architectures architectures,
      CustomerFacts customer,
      PackCatalogue packs,
      RequirementStatuses statuses,
      ReviewTasks reviews) {
    this.store = store;
    this.assessments = assessments;
    this.architectures = architectures;
    this.customer = customer;
    this.packs = packs;
    this.statuses = statuses;
    this.reviews = reviews;
  }

  /** The architecture version of a version of an assessment; none before its profile is fixed. */
  Optional<UUID> architecture(UUID versionId) {
    return store.latest(versionId).map(Profile::architectureId);
  }

  Optional<Confirmed> latestArchitecture(UUID environmentId) {
    return architectures.latestConfirmed(environmentId);
  }

  /**
   * Without a profile (an assessment from before V46) nothing can be compared: only the components
   * of the architecture are shown, and no fact counts as changed.
   */
  Impact impact(VersionRow version) {
    Confirmed latest = latestArchitecture(version.environmentId()).orElse(null);
    Profile profile = store.latest(version.versionId()).orElse(null);
    if (profile == null) {
      return new Impact(null, latest, List.of(), List.of(), List.of(), List.of());
    }
    Confirmed pinned = architectures.confirmed(profile.architectureId()).orElseThrow();
    Difference difference =
        latest == null || latest.architectureVersionId().equals(profile.architectureId())
            ? new Difference(List.of(), List.of())
            : architectures.difference(profile.architectureId(), latest.architectureVersionId());
    List<String> facts = changed(profile.facts(), customer.environment(version.versionId()));
    return new Impact(
        pinned,
        latest,
        facts,
        difference.components(),
        decisions(version, facts, difference.components()),
        requirements(version.packVersionId(), facts, difference.types()));
  }

  /** What a second person is asked to confirm: the newest architecture and the present facts. */
  Map<String, Object> proposal(VersionRow version) {
    Confirmed latest = latestArchitecture(version.environmentId()).orElseThrow();
    return Map.of(
        "architecture",
        latest.architectureVersionId().toString(),
        "versionNo",
        latest.versionNo(),
        "facts",
        customer.environment(version.versionId()));
  }

  /** False if something changed after the question; a question from before V46 names nothing. */
  boolean asProposed(VersionRow version, JsonNode proposal) {
    return !proposal.has("architecture")
        || latestArchitecture(version.environmentId())
                .filter(a ->
                    a.architectureVersionId()
                        .toString()
                        .equals(proposal.path("architecture").asString()))
                .isPresent()
            && changed(proposal.path("facts"), customer.environment(version.versionId())).isEmpty();
  }

  List<String> componentNames(UUID architectureVersionId) {
    return architectures.components(architectureVersionId).stream()
        .map(Architectures.Component::name)
        .toList();
  }

  /** Fixes the newest confirmed state and asks to confirm again what the change concerns. */
  Impact fix(VersionRow version, UUID by) {
    Impact impact = impact(version);
    if (impact.latest() == null) {
      throw ApiException.conflict(
          "ARCHITECTURE_NOT_CONFIRMED", "Confirm the architecture of this environment first");
    }
    if (impact.pinned() != null && impact.current()) {
      return impact;
    }
    store.insert(
        version.versionId(),
        impact.latest().architectureVersionId(),
        customer.environment(version.versionId()),
        by);
    Map<String, Object> cause = new HashMap<>();
    if (!impact.components().isEmpty()) {
      cause.put("components", impact.components());
    }
    if (!impact.facts().isEmpty()) {
      cause.put("facts", impact.facts());
    }
    for (ScopeRow d : impact.decisions()) {
      Map<String, Object> payload = new HashMap<>(cause);
      payload.put("componentRef", d.componentRef());
      confirmAgain(version, SCOPE_DECISION, d.id().toString(), payload, by);
    }
    Set<String> concerned = Set.copyOf(impact.requirements());
    for (RequirementStatuses.Decided d : statuses.decided(version.versionId())) {
      if (concerned.contains(d.requirementId())) {
        Map<String, Object> payload = new HashMap<>(cause);
        payload.put("dimension", d.dimension());
        payload.put("value", d.value());
        confirmAgain(version, REQUIREMENT, d.requirementId(), payload, by);
      }
    }
    return impact;
  }

  /** A second person says whether the decision still holds; an earlier question is replaced. */
  void confirmAgain(
      VersionRow version, String type, String ref, Map<String, Object> payload, UUID by) {
    reviews.cancel(version.versionId(), ReviewKind.CHANGE_CONFIRMATION, ref);
    reviews.raise(
        new ReviewTasks.NewTask(
            version.assessmentId(),
            version.versionId(),
            version.productId(),
            ReviewKind.CHANGE_CONFIRMATION,
            type,
            ref,
            by,
            payload));
  }

  /** Decisions of which a second person said that they no longer hold, and that still stand. */
  List<String> refused(UUID versionId) {
    Map<String, ScopeRow> scope = new HashMap<>();
    assessments.liveScopeDecisions(versionId).forEach(s -> scope.put(s.id().toString(), s));
    Map<String, RequirementStatuses.Decided> decided = new HashMap<>();
    statuses.decided(versionId).forEach(d -> decided.put(d.requirementId(), d));
    List<String> names = new ArrayList<>();
    for (ReviewTasks.Decided d :
        reviews.latestDecisions(versionId, ReviewKind.CHANGE_CONFIRMATION)) {
      if ("approve".equals(d.decision())) {
        continue;
      }
      if (SCOPE_DECISION.equals(d.subjectType())) {
        Optional.ofNullable(scope.get(d.subjectRef())).ifPresent(s -> names.add(s.componentRef()));
      } else {
        Optional.ofNullable(decided.get(d.subjectRef()))
            .filter(r -> !r.changedAt().isAfter(d.decidedAt()))
            .ifPresent(r -> names.add(r.requirementId()));
      }
    }
    return names;
  }

  /** Components of the fixed architecture, and others people spoke of, without a decision. */
  List<String> undecided(UUID versionId) {
    Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    architecture(versionId)
        .ifPresent(a -> architectures.components(a).forEach(c -> names.add(c.name())));
    names.addAll(customer.components(versionId).keySet());
    assessments.liveScopeDecisions(versionId).forEach(s -> names.remove(s.componentRef()));
    return List.copyOf(names);
  }

  /** Exclusions in force that no accepted, current evidence supports (FR-SCOPE-02). */
  List<String> withoutEvidence(UUID versionId) {
    Set<UUID> supported = new HashSet<>();
    store.attached(versionId).stream()
        .filter(ProfileStore.Attached::counts)
        .forEach(a -> supported.add(a.decisionId()));
    return assessments.liveScopeDecisions(versionId).stream()
        .filter(s -> "out".equals(s.decision()) && !supported.contains(s.id()))
        .map(ScopeRow::componentRef)
        .toList();
  }

  List<ProfileStore.Attached> attached(UUID versionId) {
    return store.attached(versionId);
  }

  /** Attaches accepted evidence to an exclusion; an approved one has to be confirmed again. */
  void attach(VersionRow version, ScopeRow decision, Collection<UUID> evidenceIds, UUID by) {
    store.attach(version.versionId(), decision.id(), evidenceIds, by);
    if ("accepted".equals(decision.approvalState())) {
      confirmAgain(
          version,
          SCOPE_DECISION,
          decision.id().toString(),
          Map.of("componentRef", decision.componentRef(), "evidence", true),
          by);
    }
  }

  /** The components of the fixed architecture by name, whatever the capitals. */
  Map<String, Architectures.Component> components(UUID versionId) {
    Map<String, Architectures.Component> byName =
        new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    architecture(versionId)
        .ifPresent(a -> architectures.components(a).forEach(c -> byName.put(c.name(), c)));
    return byName;
  }

  private List<ScopeRow> decisions(
      VersionRow version, List<String> facts, List<String> components) {
    Set<String> touched = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    touched.addAll(components);
    boolean all =
        packs.rulesOfType(version.packVersionId(), "scope").stream().anyMatch(r -> uses(r, facts));
    return assessments.liveScopeDecisions(version.versionId()).stream()
        .filter(s -> Set.of("not_required", "accepted").contains(s.approvalState()))
        .filter(s -> all || touched.contains(s.componentRef()))
        .toList();
  }

  /** Those whose applicability rules use a changed fact, or whose evidence is about these kinds. */
  private List<String> requirements(
      UUID packVersionId, List<String> facts, Collection<String> types) {
    Set<String> concerned = new HashSet<>();
    packs.rulesOfType(packVersionId, "applicability").stream()
        .filter(r -> uses(r, facts))
        .flatMap(r -> r.definition().path("requirementIds").valueStream())
        .forEach(id -> concerned.add(id.asString()));
    packs.evidenceDefinitions(packVersionId).stream()
        .filter(d -> d.targetComponentTypes().stream().anyMatch(types::contains))
        .forEach(d -> concerned.addAll(d.requirementIds()));
    return packs.requirements(packVersionId).stream()
        .filter(PackCatalogue.Requirement::assessable)
        .map(PackCatalogue.Requirement::requirementId)
        .filter(concerned::contains)
        .toList();
  }

  private static boolean uses(PackCatalogue.Rule rule, List<String> facts) {
    return rule.definition()
        .path("inputFacts")
        .valueStream()
        .anyMatch(f -> facts.stream().anyMatch(n -> f.asString().equals("environment." + n)));
  }

  private static List<String> changed(JsonNode before, ObjectNode now) {
    return Stream.concat(before.propertyNames().stream(), now.propertyNames().stream())
        .distinct()
        .filter(n -> !before.path(n).toString().equals(now.path(n).toString()))
        .sorted()
        .toList();
  }
}
