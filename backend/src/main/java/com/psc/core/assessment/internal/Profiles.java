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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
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

  private static final Set<ReviewKind> REQUIREMENT_APPROVALS =
      Set.of(
          ReviewKind.NOT_APPLICABLE_APPROVAL,
          ReviewKind.VERIFICATION_ESCALATION,
          ReviewKind.FINDING_ACCEPTANCE);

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
   * Without a profile (an assessment from before V46) nothing can be compared: whatever was left
   * out, called not applicable or concluded is to be confirmed on the first one.
   */
  Impact impact(VersionRow version) {
    Confirmed latest = latestArchitecture(version.environmentId()).orElse(null);
    Profile profile = store.latest(version.versionId()).orElse(null);
    if (profile == null) {
      return new Impact(
          null,
          latest,
          List.of(),
          List.of(),
          assessments.liveScopeDecisions(version.versionId()).stream()
              .filter(s -> "out".equals(s.decision()) && "accepted".equals(s.approvalState()))
              .toList(),
          statuses.decided(version.versionId()).stream()
              .map(RequirementStatuses.Decided::requirementId)
              .toList());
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
        requirements(version, facts, difference));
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

  /** False if something changed after the question, or if it names nothing (before V46). */
  boolean asProposed(VersionRow version, JsonNode proposal) {
    return latestArchitecture(version.environmentId())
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
    Set<String> refused = refusedSubjects(version.versionId());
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
    if (impact.pinned() != null) {
      cause.put("since", impact.pinned().architectureVersionId().toString());
    }
    // What a reviewer approves rests on these surroundings: an open question is looked at anew.
    reviews.renew(version.versionId(), ReviewKind.SCOPE_APPROVAL, null);
    for (ScopeRow d : impact.decisions()) {
      if (refused.contains(d.id().toString())) {
        continue; // it stays refused; asking again would take that back
      }
      Map<String, Object> payload = new HashMap<>(cause);
      payload.put("componentRef", d.componentRef());
      confirmAgain(version, SCOPE_DECISION, d.id().toString(), payload, by);
    }
    Set<String> concerned = Set.copyOf(impact.requirements());
    for (ReviewTasks.LiveTask open : reviews.live(version.versionId())) {
      if (REQUIREMENT_APPROVALS.contains(open.kind()) && concerned.contains(open.subjectRef())) {
        reviews.renew(version.versionId(), open.kind(), open.subjectRef());
      }
    }
    for (RequirementStatuses.Decided d : statuses.decided(version.versionId())) {
      if (concerned.contains(d.requirementId()) && !refused.contains(d.requirementId())) {
        Map<String, Object> payload = new HashMap<>(cause);
        payload.put("dimension", d.dimension());
        payload.put("value", d.value());
        confirmAgain(version, REQUIREMENT, d.requirementId(), payload, by);
      }
    }
    return impact;
  }

  /**
   * A second person says whether the decision still holds. A question that is still open goes on in
   * the new one, with its causes and with who asked.
   */
  void confirmAgain(
      VersionRow version, String type, String ref, Map<String, Object> payload, UUID by) {
    Map<String, Object> asked = new HashMap<>(payload);
    Set<String> askers = new TreeSet<>(Set.of(by.toString()));
    reviews
        .liveTask(version.versionId(), ReviewKind.CHANGE_CONFIRMATION, ref)
        .ifPresent(open -> {
          for (String cause : List.of("components", "facts")) {
            Set<String> all = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            open.payload().path(cause).valueStream().forEach(v -> all.add(v.asString()));
            if (payload.get(cause) instanceof Collection<?> more) {
              more.forEach(v -> all.add(v.toString()));
            }
            if (!all.isEmpty()) {
              asked.put(cause, List.copyOf(all));
            }
          }
          if (open.payload().path("evidence").asBoolean(false)) {
            asked.put("evidence", true);
          }
          if (open.payload().has("since")) {
            asked.put("since", open.payload().path("since").asString());
          }
          askers.add(open.requestedBy().toString());
          open.payload().path("askedBy").valueStream().forEach(v -> askers.add(v.asString()));
        });
    asked.put("askedBy", List.copyOf(askers));
    reviews.raise(
        new ReviewTasks.NewTask(
            version.assessmentId(),
            version.versionId(),
            version.productId(),
            ReviewKind.CHANGE_CONFIRMATION,
            type,
            ref,
            by,
            asked));
  }

  /** Ids of scope decisions and requirements that were refused and still stand. */
  private Set<String> refusedSubjects(UUID versionId) {
    Set<String> refs = new HashSet<>();
    stillRefused(versionId, (ref, name) -> refs.add(ref));
    return refs;
  }

  /** Decisions of which a second person said that they no longer hold, and that still stand. */
  List<String> refused(UUID versionId) {
    List<String> names = new ArrayList<>();
    stillRefused(versionId, (ref, name) -> names.add(name));
    return names;
  }

  private void stillRefused(UUID versionId, BiConsumer<String, String> found) {
    Map<String, ScopeRow> scope = new HashMap<>();
    assessments.liveScopeDecisions(versionId).forEach(s -> scope.put(s.id().toString(), s));
    Map<String, RequirementStatuses.Decided> decided = new HashMap<>();
    statuses.decided(versionId).forEach(d -> decided.put(d.requirementId(), d));
    for (ReviewTasks.Decided d :
        reviews.latestDecisions(versionId, ReviewKind.CHANGE_CONFIRMATION)) {
      if ("approve".equals(d.decision())) {
        continue;
      }
      if (SCOPE_DECISION.equals(d.subjectType())) {
        Optional.ofNullable(scope.get(d.subjectRef()))
            .ifPresent(s -> found.accept(d.subjectRef(), s.componentRef()));
      } else {
        Optional.ofNullable(decided.get(d.subjectRef()))
            .filter(r -> !r.decidedAfter(d.decidedAt()))
            .ifPresent(r -> found.accept(d.subjectRef(), r.requirementId()));
      }
    }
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

  /** Components in scope only because the AI said so; no person confirmed it. */
  List<String> onlyByAi(UUID versionId) {
    return assessments.liveScopeDecisions(versionId).stream()
        .filter(s -> "in".equals(s.decision()) && "ai".equals(s.source()))
        .map(ScopeRow::componentRef)
        .toList();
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
    if (refusedSubjects(version.versionId()).contains(decision.id().toString())) {
      throw ApiException.conflict(
          "SCOPE_EXCLUSION_REFUSED",
          "A second person said that this exclusion no longer holds. It changes only in a new"
              + " version of the assessment");
    }
    if (store.attach(version.versionId(), decision.id(), evidenceIds, by) == 0) {
      return; // nothing new to look at
    }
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

  /** Who answers for what the fixed architecture says of a component, also for what went. */
  Set<UUID> authors(UUID versionId, JsonNode question, String component) {
    return architecture(versionId)
        .map(a ->
            architectures.authors(
                a,
                question.has("since") ? UUID.fromString(question.path("since").asString()) : null,
                component))
        .orElse(Set.of());
  }

  boolean fixed(UUID versionId) {
    return store.latest(versionId).isPresent();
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

  /**
   * Those whose applicability rules use a changed fact. After a change of the architecture also
   * whatever is called not applicable, for that rests on what the environment does not have, and
   * all requirements but those whose evidence is only about other kinds of components. When the
   * standard does not say which kinds, or names kinds the architecture does not know, a person
   * looks.
   */
  private List<String> requirements(VersionRow version, List<String> facts, Difference difference) {
    UUID packVersionId = version.packVersionId();
    Set<String> concerned = new HashSet<>();
    packs.rulesOfType(packVersionId, "applicability").stream()
        .filter(r -> uses(r, facts))
        .flatMap(r -> r.definition().path("requirementIds").valueStream())
        .forEach(id -> concerned.add(id.asString()));
    Set<String> unconcerned = new HashSet<>();
    if (!difference.components().isEmpty()) {
      Set<String> known = architectures.componentTypes();
      packs
          .evidenceDefinitions(packVersionId)
          .forEach(d -> {
            List<String> targets = d.targetComponentTypes();
            boolean other =
                !targets.isEmpty()
                    && known.containsAll(targets)
                    && Collections.disjoint(targets, difference.types());
            (other ? unconcerned : concerned).addAll(d.requirementIds());
          });
      statuses.decided(version.versionId()).stream()
          .filter(d -> "applicability".equals(d.dimension()))
          .forEach(d -> concerned.add(d.requirementId()));
    }
    boolean architectureChanged = !difference.components().isEmpty();
    return packs.requirements(packVersionId).stream()
        .filter(PackCatalogue.Requirement::assessable)
        .map(PackCatalogue.Requirement::requirementId)
        .filter(id -> concerned.contains(id) || architectureChanged && !unconcerned.contains(id))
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
