package com.psc.core.assessment.internal;

import com.psc.core.assessment.DraftReports;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.Lifecycle;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Core-computed exit predicates over business state (LLD section 4, ADR-0025 amendments 1 and 7).
 * Each returns its evaluation: {@code met} or {@code not_met} (with a code and message, which
 * blocks the transition). Older history entries also hold {@code not_yet_available}.
 */
@Component
class LifecyclePredicates implements LifecycleConditions {

  /** From scoping on, every step forward needs the profile as it is now and nothing in doubt. */
  private static final Set<String> RESTS_ON_PROFILE =
      Set.of(
          "scoping",
          "scope_review",
          "applicability",
          "planning",
          "collection",
          "testing_authorization",
          "pending_test_results",
          "validation",
          "verification",
          "gap_analysis",
          "remediation",
          "reporting",
          "final_review");

  /** Here components are still being decided; at the end of scope_review all must be. */
  private static final Set<String> DECIDING = Set.of("scoping", "scope_review");

  private static final Set<String> BACK = Set.of("discovery", "scoping", Lifecycle.CANCELLED);

  /** How many requirements a message names. */
  private static final int NAMED = 10;

  private static final String REMEDY = "correct the facts or start a new version";

  private final AssessmentStore store;
  private final RequirementStatuses statuses;
  private final ReviewTasks reviews;
  private final DraftReports draftReports;
  private final RulePreviews rules;
  private final Guardrails guardrails;
  private final PackCatalogue packs;
  private final EvidencePlans plans;
  private final Profiles profiles;

  LifecyclePredicates(
      AssessmentStore store,
      RequirementStatuses statuses,
      ReviewTasks reviews,
      DraftReports draftReports,
      RulePreviews rules,
      Guardrails guardrails,
      PackCatalogue packs,
      EvidencePlans plans,
      Profiles profiles) {
    this.store = store;
    this.statuses = statuses;
    this.reviews = reviews;
    this.draftReports = draftReports;
    this.rules = rules;
    this.guardrails = guardrails;
    this.packs = packs;
    this.plans = plans;
    this.profiles = profiles;
  }

  @Override
  public List<Condition> evaluate(VersionContext version, String to) {
    String from = version.lifecycleState();
    List<Condition> results = new ArrayList<>();
    if (RESTS_ON_PROFILE.contains(from) && !BACK.contains(to)) {
      results.add(profileFixed(version));
      results.add(profileCurrent(version));
      results.add(changesConfirmed(version));
      // A component that a later architecture adds needs a decision too.
      if (!DECIDING.contains(from)) {
        results.add(componentsDecided(version));
      }
    }
    switch (from + "->" + to) {
      case "discovery->profile_confirmation" -> results.add(architectureConfirmed(version));
      case "profile_confirmation->scoping" ->
          results.add(profileDecision(version, "approve", "profile_confirmed"));
      case "profile_confirmation->discovery" ->
          results.add(profileDecision(version, "reject", "profile_rejected"));
      case "scoping->scope_review" -> {
        boolean any = !store.liveScopeDecisions(version.versionId()).isEmpty();
        results.add(
            any
                ? Condition.met("scope_decisions_proposed")
                : Condition.notMet(
                    "scope_decisions_proposed",
                    "LIFECYCLE_NO_SCOPE_DECISIONS",
                    "Propose at least one scope decision first"));
      }
      case "scope_review->applicability" -> {
        results.add(componentsDecided(version));
        results.add(aiScopeConfirmed(version));
        results.add(scopeApproved(version));
        results.add(exclusionsHold(version));
        results.add(exclusionsEvidenced(version));
      }
      case "applicability->planning" -> {
        Counts counts = statuses.counts(version.versionId());
        results.add(
            counts.undetermined() == 0
                ? Condition.met("applicability_resolved")
                : Condition.notMet(
                    "applicability_resolved",
                    "LIFECYCLE_APPLICABILITY_UNDETERMINED",
                    counts.undetermined() + " requirement(s) have undetermined applicability"));
        results.add(notApplicableHolds(version));
      }
      case "planning->collection" -> {
        results.add(planComplete(version));
        results.add(evidenceAskedFor(version));
      }
      case "collection->testing_authorization" -> {
        Counts counts = statuses.counts(version.versionId());
        results.add(
            counts.testsRequired() > 0
                ? Condition.met("tests_planned")
                : Condition.notMet(
                    "tests_planned",
                    "LIFECYCLE_NO_TESTS_PLANNED",
                    "No Core-recorded test plan needs authorization"));
      }
      case "collection->validation" -> {
        results.add(evidenceAttempted(version));
        results.add(testsAuthorized(version));
        // A permitted test runs first: that way leads over pending_test_results.
        results.add(testsDone(version));
      }
      case "testing_authorization->pending_test_results" -> results.add(testsAuthorized(version));
      case "pending_test_results->validation" -> {
        // The way over the tests is no way around; by now their results are evidence too.
        results.add(evidenceAttempted(version));
        results.add(testsDone(version));
        // A permission that ended meanwhile leaves a test that was not done.
        results.add(testsAuthorized(version));
      }
      case "remediation->validation" -> results.add(evidenceAttempted(version));
      case "verification->gap_analysis" -> results.add(confirmationsDecided(version));
      case "reporting->final_review" ->
          results.add(
              draftReports.exists(version.versionId())
                  ? Condition.met("draft_report")
                  : Condition.notMet(
                      "draft_report",
                      "LIFECYCLE_NO_DRAFT_REPORT",
                      "Create a gap assessment report of the present results first"));
      case Lifecycle.COMPLETED_FROM + "->" + Lifecycle.APPROVED -> {
        guardrails
            .completionBlockers(
                version.versionId(),
                reviews.live(version.versionId()).size(),
                packs.pinned(version.packVersionId()).orElseThrow().version().defective())
            .forEach(b -> results.add(Condition.notMet("G12", b.get("code"), b.get("message"))));
        if (results.stream().noneMatch(Condition::blocks)) {
          results.add(Condition.met("G12"));
        }
        results.add(exclusionsHold(version));
        results.add(exclusionsEvidenced(version));
        results.add(notApplicableHolds(version));
        results.add(planComplete(version));
      }
      default -> results.add(Condition.met("edge_allowed"));
    }
    return results;
  }

  private Condition profileDecision(VersionContext version, String wanted, String predicate) {
    boolean pending =
        reviews.live(version.versionId()).stream()
            .anyMatch(t -> t.kind() == ReviewKind.PROFILE_CONFIRMATION);
    if (pending) {
      return Condition.notMet(
          predicate, "LIFECYCLE_PROFILE_NOT_DECIDED", "The profile confirmation review is pending");
    }
    Optional<String> decision = store.profileAnswer(version.versionId());
    if (decision.isPresent() && decision.get().equals(wanted)) {
      return Condition.met(predicate);
    }
    return Condition.notMet(
        predicate,
        "LIFECYCLE_PROFILE_NOT_DECIDED",
        "The profile confirmation review must be "
            + ("approve".equals(wanted) ? "approved" : "rejected"));
  }

  private Condition architectureConfirmed(VersionContext version) {
    return profiles.latestArchitecture(row(version).environmentId()).isPresent()
        ? Condition.met("architecture_confirmed")
        : Condition.notMet(
            "architecture_confirmed",
            "LIFECYCLE_NO_ARCHITECTURE",
            "Record the systems of this environment and confirm them first");
  }

  /** Also for an assessment from before there were profiles: it gets its first one (V46). */
  private Condition profileFixed(VersionContext version) {
    return profiles.fixed(version.versionId())
        ? Condition.met("profile_fixed")
        : Condition.notMet(
            "profile_fixed",
            "LIFECYCLE_PROFILE_MISSING",
            "This assessment rests on no architecture yet. Record and confirm the architecture of"
                + " the environment, then take it over under Scope");
  }

  private Condition profileCurrent(VersionContext version) {
    return profiles.impact(row(version)).current()
        ? Condition.met("profile_current")
        : Condition.notMet(
            "profile_current",
            "LIFECYCLE_PROFILE_CHANGED",
            "The architecture or the facts about the environment changed; look at what the change"
                + " concerns and bring the profile up to date");
  }

  /** Nothing goes on while a change leaves a decision in doubt (FR-CONT-03). */
  private Condition changesConfirmed(VersionContext version) {
    long open =
        reviews.live(version.versionId()).stream()
            .filter(t -> t.kind() == ReviewKind.CHANGE_CONFIRMATION)
            .count();
    List<String> refused = profiles.refused(version.versionId());
    if (open == 0 && refused.isEmpty()) {
      return Condition.met("changes_confirmed");
    }
    return Condition.notMet(
        "changes_confirmed",
        "LIFECYCLE_CHANGES_NOT_CONFIRMED",
        open > 0
            ? open + " decision(s) have to be confirmed again after a change"
            : "No longer valid after a change: "
                + named(refused)
                + ". Decide again; what was approved as out of scope or not applicable changes only"
                + " in a new version of the assessment");
  }

  private Condition componentsDecided(VersionContext version) {
    List<String> left = profiles.undecided(version.versionId());
    return left.isEmpty()
        ? Condition.met("components_decided")
        : Condition.notMet(
            "components_decided",
            "LIFECYCLE_COMPONENTS_UNDECIDED",
            left.size()
                + " component(s) without a scope decision"
                + (TenantContextHolder.require().hasAnyRole(AssessmentService.READS_ARCHITECTURE)
                    ? ": " + named(left)
                    : "")
                + ". After scope review that needs a new version of the assessment");
  }

  /**
   * What the AI left out needs an approval anyway; what it put in scope, a person stands behind.
   */
  private Condition aiScopeConfirmed(VersionContext version) {
    List<String> open = profiles.onlyByAi(version.versionId());
    return open.isEmpty()
        ? Condition.met("ai_scope_confirmed")
        : Condition.notMet(
            "ai_scope_confirmed",
            "LIFECYCLE_AI_SCOPE_UNCONFIRMED",
            "Put in scope by the AI and not confirmed by a person: " + named(open));
  }

  private Condition exclusionsEvidenced(VersionContext version) {
    List<String> without = profiles.withoutEvidence(version.versionId());
    return without.isEmpty()
        ? Condition.met("exclusions_evidenced")
        : Condition.notMet(
            "exclusions_evidenced",
            "LIFECYCLE_EXCLUSION_WITHOUT_EVIDENCE",
            "Out of scope without accepted, current evidence: " + named(without));
  }

  private VersionRow row(VersionContext version) {
    return store.byVersionId(version.versionId()).orElseThrow();
  }

  private Condition scopeApproved(VersionContext version) {
    List<ScopeRow> live = store.liveScopeDecisions(version.versionId());
    if (live.isEmpty()) {
      return Condition.notMet(
          "scope_approved", "LIFECYCLE_NO_SCOPE_DECISIONS", "No scope decision exists");
    }
    long pending = live.stream().filter(s -> "pending".equals(s.approvalState())).count();
    long rejected = live.stream().filter(s -> "rejected".equals(s.approvalState())).count();
    if (pending > 0 || rejected > 0) {
      return Condition.notMet(
          "scope_approved",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          pending + " exclusion(s) pending and " + rejected + " rejected; revise or approve them");
    }
    return Condition.met("scope_approved");
  }

  /**
   * An exclusion the AI proposed rests on facts: if those changed since, it has no basis. What a
   * person left out must at least not be in scope by the confirmed facts.
   */
  private Condition exclusionsHold(VersionContext version) {
    int twice = store.decidedTwice(version.versionId()).size();
    if (twice > 0) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          twice
              + " component(s) have two decisions under names that differ in capitals only. Decide"
              + " on them again in scoping; where an exclusion is approved already, this needs a new"
              + " version of the assessment");
    }
    // In scope review, scope_approved already names those that wait or were refused.
    long waiting =
        store.liveScopeDecisions(version.versionId()).stream()
            .filter(s -> Set.of("pending", "rejected").contains(s.approvalState()))
            .count();
    if (waiting > 0 && !"scope_review".equals(version.lifecycleState())) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          waiting
              + " exclusion(s) wait for a second person or were refused; decide the open reviews,"
              + " or revise the exclusions in scoping");
    }
    long unapproved = store.exclusionsWithoutApproval(version.versionId());
    if (unapproved > 0) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          unapproved
              + " exclusion(s) have no approval by a second person; this needs a new version of"
              + " the assessment");
    }
    List<ScopeRow> excluded =
        store.liveScopeDecisions(version.versionId()).stream()
            .filter(s -> "out".equals(s.decision()))
            .toList();
    Map<String, String> results =
        rules.scopeOf(version, excluded.stream().map(ScopeRow::componentRef).toList());
    long changed =
        excluded.stream()
            .filter(s -> {
              String result = results.getOrDefault(s.componentRef(), "investigate");
              return "ai".equals(s.source())
                  ? !"investigate".equals(result)
                  : "in_scope".equals(result);
            })
            .count();
    return changed == 0
        ? Condition.met("exclusions_supported")
        : Condition.notMet(
            "exclusions_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed + " exclusion(s) no longer follow from the facts; " + REMEDY);
  }

  private Condition notApplicableHolds(VersionContext version) {
    int changed = rules.withoutBasis(version).size();
    return changed == 0
        ? Condition.met("not_applicable_supported")
        : Condition.notMet(
            "not_applicable_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed
                + " requirement(s) marked not applicable no longer follow from the facts; "
                + REMEDY);
  }

  /** Nothing the pinned catalogue asks for is missing in the plan (FR-COV-03). */
  private Condition planComplete(VersionContext version) {
    List<String> missing = plans.missing(version.versionId());
    return missing.isEmpty()
        ? Condition.met("evidence_plan_complete")
        : Condition.notMet(
            "evidence_plan_complete",
            "LIFECYCLE_EVIDENCE_PLAN_INCOMPLETE",
            missing.size()
                + " requirement(s) or testing procedure(s) are missing in the evidence plan: "
                + named(missing)
                + ". Nothing may be left out, so this has to be repaired first");
  }

  private static String named(List<String> ids) {
    return String.join(", ", ids.subList(0, Math.min(NAMED, ids.size())))
        + (ids.size() > NAMED ? " and more" : "");
  }

  /** Somebody asked for evidence, or there is nothing to ask for (ADR-0025 am. 7). */
  private Condition evidenceAskedFor(VersionContext version) {
    return statuses.counts(version.versionId()).evidenceRequested() > 0
            || statuses.evidenceNotRequested(version.versionId()).isEmpty()
        ? Condition.met("plans_saved")
        : Condition.notMet(
            "plans_saved",
            "LIFECYCLE_NO_EVIDENCE_REQUESTED",
            "Ask for evidence first: no requirement that applies has any requested or received");
  }

  private Condition evidenceAttempted(VersionContext version) {
    List<String> left = statuses.evidenceNotRequested(version.versionId());
    if (left.isEmpty()) {
      return Condition.met("collection_attempted");
    }
    return Condition.notMet(
        "collection_attempted",
        "LIFECYCLE_EVIDENCE_NOT_REQUESTED",
        left.size()
            + " requirement(s) without requested or received evidence: "
            + named(left)
            + ". Ask for it, collect it from a connected system, or record under the requirement"
            + " that it is missing");
  }

  /** A critical result waits for the second person; approved or rejected, it is decided. */
  private Condition confirmationsDecided(VersionContext version) {
    long open =
        reviews.live(version.versionId()).stream()
            .filter(t -> t.kind() == ReviewKind.VERIFICATION_ESCALATION)
            .count();
    return open == 0
        ? Condition.met("verifications_recorded")
        : Condition.notMet(
            "verifications_recorded",
            "LIFECYCLE_CONFIRMATIONS_OPEN",
            open + " critical result(s) wait for the confirmation of a second person");
  }

  private Condition testsDone(VersionContext version) {
    int open = statuses.counts(version.versionId()).testsInProgress();
    return open == 0
        ? Condition.met("test_jobs_terminal")
        : Condition.notMet(
            "test_jobs_terminal",
            "LIFECYCLE_TESTS_IN_PROGRESS",
            open + " test(s) are permitted or running and not done yet");
  }

  private Condition testsAuthorized(VersionContext version) {
    Counts counts = statuses.counts(version.versionId());
    return counts.testsAwaitingAuthorization() == 0
        ? Condition.met("tests_authorized_or_blocked")
        : Condition.notMet(
            "tests_authorized_or_blocked",
            "LIFECYCLE_TESTS_AWAITING_AUTHORIZATION",
            counts.testsAwaitingAuthorization() + " test(s) await authorization");
  }
}
