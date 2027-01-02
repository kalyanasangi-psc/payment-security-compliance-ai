package com.psc.core.assessment.internal;

import com.psc.core.assessment.AssessmentSteps;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.shared.web.ApiException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link AssessmentSteps} over the service people use. */
@Component
class LedSteps implements AssessmentSteps {

  /**
   * The only steps Core takes by itself, all forward. Leaving discovery, choosing between repair
   * and report, going back, completing and cancelling are for people.
   */
  private static final Map<String, Set<String>> ALLOWED =
      Map.ofEntries(
          Map.entry("created", Set.of("discovery")),
          Map.entry("profile_confirmation", Set.of("scoping")),
          Map.entry("scoping", Set.of("scope_review")),
          Map.entry("scope_review", Set.of("applicability")),
          Map.entry("applicability", Set.of("planning")),
          Map.entry("planning", Set.of("collection")),
          Map.entry("collection", Set.of("testing_authorization", "validation")),
          Map.entry("testing_authorization", Set.of("pending_test_results")),
          Map.entry("pending_test_results", Set.of("validation")),
          Map.entry("validation", Set.of("verification")),
          Map.entry("verification", Set.of("gap_analysis")),
          Map.entry("gap_analysis", Set.of("reporting")),
          Map.entry("reporting", Set.of("final_review")));

  private final AssessmentService assessments;
  private final AssessmentStore store;

  LedSteps(AssessmentService assessments, AssessmentStore store) {
    this.assessments = assessments;
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void take(UUID assessmentId, UUID versionId, String from, String to, String rationale) {
    if (!ALLOWED.getOrDefault(from, Set.of()).contains(to)) {
      throw new IllegalStateException("not a step Core takes: " + from + " to " + to);
    }
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    if (!versionId.equals(row.versionId()) || !from.equals(row.lifecycleState())) {
      throw ApiException.conflict("STATE_CHANGED", "The assessment went on meanwhile");
    }
    assessments.transition(assessmentId, to, rationale, AssessmentService.etag(row));
  }
}
