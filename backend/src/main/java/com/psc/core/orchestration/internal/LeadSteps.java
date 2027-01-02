package com.psc.core.orchestration.internal;

import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.LedRuns.Progress;
import com.psc.core.agentrun.LedRuns.Work;
import com.psc.core.assessment.AssessmentSteps;
import com.psc.core.evidence.PlannedRequests;
import com.psc.core.reporting.ReportDrafts;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.LifecycleConditions.Condition;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The next thing to do in an assessment Core leads, decided from its stored state alone: nothing is
 * remembered here, so after a crash the next look goes on from where the database is. At most one
 * thing happens per call; each is safe to repeat.
 */
@Component
class LeadSteps {

  /** What people have to decide before the results count as verified. */
  private static final Set<ReviewKind> RESULTS =
      Set.of(
          ReviewKind.FINDING_ACCEPTANCE,
          ReviewKind.VERIFICATION_ESCALATION,
          ReviewKind.AI_REVIEW_REQUEST,
          ReviewKind.CHANGE_CONFIRMATION,
          ReviewKind.NOT_APPLICABLE_APPROVAL);

  private final VersionLookup versions;
  private final LifecycleConditions conditions;
  private final AssessmentSteps steps;
  private final LedRuns runs;
  private final PlannedRequests requests;
  private final ReviewTasks reviews;
  private final RequirementStatuses statuses;
  private final ReportDrafts drafts;
  private final TransactionTemplate transactions;

  LeadSteps(
      VersionLookup versions,
      LifecycleConditions conditions,
      AssessmentSteps steps,
      LedRuns runs,
      PlannedRequests requests,
      ReviewTasks reviews,
      RequirementStatuses statuses,
      ReportDrafts drafts,
      PlatformTransactionManager transactionManager) {
    this.versions = versions;
    this.conditions = conditions;
    this.steps = steps;
    this.runs = runs;
    this.requests = requests;
    this.reviews = reviews;
    this.statuses = statuses;
    this.drafts = drafts;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Does the next thing, or says what the assessment waits for. Outside any transaction. */
  Wait next(UUID versionId) {
    VersionContext v = in(() -> versions.byId(versionId).orElseThrow(ApiException::notFound));
    if (v.immutable()) {
      return Wait.person(Wait.ENDED, null);
    }
    return switch (v.lifecycleState()) {
      case "created" -> move(v, "discovery");
      case "discovery" ->
          ai(v, Work.DISCOVERY, () -> Wait.person("discovery", "profile_confirmation"));
      case "profile_confirmation" -> move(v, "scoping");
      case "scoping" -> ai(v, Work.SCOPING, () -> move(v, "scope_review"));
      case "scope_review" -> move(v, "applicability");
      case "applicability" -> ai(v, Work.SCOPING, () -> applicable(v));
      case "planning" -> ai(v, Work.PLANNING, () -> askOr(v, () -> move(v, "collection")));
      case "collection" -> askOr(v, () -> collected(v));
      case "testing_authorization" -> move(v, "pending_test_results");
      case "pending_test_results" -> move(v, "validation");
      case "validation" -> ai(v, Work.VALIDATION, () -> move(v, "verification"));
      // Evidence that came after the validation is judged here: there is no step back to it.
      case "verification" ->
          ai(v, Work.VALIDATION, () -> ai(v, Work.SECOND_OPINION, () -> verified(v)));
      case "gap_analysis" -> gaps(v);
      case "remediation" -> Wait.person("remediation", "validation");
      case "reporting" -> ai(v, Work.REPORTING, () -> drafted(v));
      case "final_review" -> Wait.person("final_review", null);
      default -> Wait.person(Wait.ENDED, null);
    };
  }

  /** Runs of this kind until nothing is left for them, then goes on. */
  private Wait ai(VersionContext v, Work work, Supplier<Wait> then) {
    String state = v.lifecycleState();
    if (!runs.available()) {
      return Wait.later("ai_unavailable", state, Duration.ofMinutes(1));
    }
    return switch (runs.proceed(v.assessmentId(), v.versionId(), work)) {
      case NOTHING_LEFT -> then.get();
      case WORKING -> Wait.ai(state);
      case NO_ROOM -> Wait.later("limit_reached", state, Duration.ofMinutes(1));
      case NO_MONEY -> Wait.later("money_limit", state, Duration.ofMinutes(30));
      case KEEPS_FAILING -> Wait.later("ai_keeps_failing", state, Duration.ofMinutes(5));
      case UNAVAILABLE -> Wait.later("ai_unavailable", state, Duration.ofSeconds(20));
      case OTHER_RUN -> Wait.person("other_run", state);
    };
  }

  /** Asks for what the plan names, a few at a time, then goes on. */
  private Wait askOr(VersionContext v, Supplier<Wait> then) {
    return in(() -> isCurrent(v) ? requests.ask(v.assessmentId()) : 0) > 0
        ? Wait.now(v.lifecycleState())
        : then.get();
  }

  /** Not for a version that a new one has just replaced. */
  private boolean isCurrent(VersionContext v) {
    return versions
        .current(v.assessmentId())
        .filter(c -> c.versionId().equals(v.versionId()))
        .isPresent();
  }

  private Wait collected(VersionContext v) {
    if (in(() -> requests.open(v.versionId())) > 0) {
      return Wait.person("evidence", "validation");
    }
    // Tests that people planned need their permission first.
    return met(v, "validation") || !met(v, "testing_authorization")
        ? move(v, "validation")
        : move(v, "testing_authorization");
  }

  /** Nobody is asked for evidence of what may not apply before that is decided. */
  private Wait applicable(VersionContext v) {
    return open(v, Set.of(ReviewKind.NOT_APPLICABLE_APPROVAL))
        ? Wait.person("reviews", "planning")
        : move(v, "planning");
  }

  private boolean open(VersionContext v, Set<ReviewKind> kinds) {
    return in(() -> reviews.live(v.versionId())).stream().anyMatch(t -> kinds.contains(t.kind()));
  }

  /** People look at every result of the AI, and judge what it left to them. */
  private Wait verified(VersionContext v) {
    if (open(v, RESULTS)) {
      return Wait.person("reviews", "gap_analysis");
    }
    return complete(v) ? move(v, "gap_analysis") : Wait.person("unassessed", "gap_analysis");
  }

  /** The draft is made also when the AI wrote nothing for it: it is made from the data. */
  private Wait drafted(VersionContext v) {
    in(() -> {
      if (isCurrent(v)) {
        drafts.make(v.assessmentId());
      }
      return true;
    });
    return move(v, "final_review");
  }

  private Wait gaps(VersionContext v) {
    if (!complete(v)) {
      return Wait.person("unassessed", "reporting");
    }
    return in(() -> statuses.counts(v.versionId())).outstandingGaps() == 0
        ? move(v, "reporting")
        : Wait.person("gaps_open", "reporting");
  }

  /** Every requirement has a result, or does not apply. */
  private boolean complete(VersionContext v) {
    Progress p = in(() -> runs.progress(v.versionId()));
    return p.leftToPerson() == 0 && p.waiting() == 0 && p.undetermined() == 0;
  }

  private Wait move(VersionContext v, String to) {
    if (!met(v, to)) {
      return Wait.person(Wait.CONDITIONS, to);
    }
    try {
      in(() -> {
        steps.take(
            v.assessmentId(),
            v.versionId(),
            v.lifecycleState(),
            to,
            "AI-led: the conditions of this step are met");
        return null;
      });
      return Wait.now(to);
    } catch (ApiException e) {
      // Somebody was quicker, or a condition changed in between: look again.
      return Wait.later("retrying", to, Duration.ofSeconds(5));
    }
  }

  private boolean met(VersionContext v, String to) {
    List<Condition> all = in(() -> conditions.evaluate(v, to));
    return all.stream().noneMatch(Condition::blocks);
  }

  private <T> T in(Supplier<T> work) {
    return transactions.execute(s -> work.get());
  }
}
