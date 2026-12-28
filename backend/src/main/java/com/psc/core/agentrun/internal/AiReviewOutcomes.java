package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Decisions on AI escalations ({@code ai_review_request}: {@code request_human_review} and
 * verification disagreement). A decision acknowledges the escalation and changes no status:
 * reviewers act on the requirement through the normal proposal and acceptance operations. The
 * initiators of runs that touched the requirement may not decide (SoD).
 */
@Component
class AiReviewOutcomes implements ReviewOutcomes {

  private static final Set<Role> DECIDERS =
      Set.of(Role.INTERNAL_ASSESSOR, Role.EXTERNAL_ASSESSOR, Role.COMPLIANCE_MANAGER);

  private final AgentRunStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;

  AiReviewOutcomes(AgentRunStore store, VersionLookup versions, PackCatalogue catalogue) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
  }

  @Override
  public Set<ReviewKind> kinds() {
    return Set.of(ReviewKind.AI_REVIEW_REQUEST);
  }

  @Override
  public Set<Role> deciders(ReviewKind kind) {
    return DECIDERS;
  }

  @Override
  public Set<UUID> conflicted(ReviewTasks.Task task) {
    return store.initiators(task.versionId(), task.subjectRef());
  }

  @Override
  public Subject describe(ReviewTasks.Task task) {
    UUID packVersion =
        versions.byId(task.versionId()).orElseThrow(ApiException::notFound).packVersionId();
    return new Subject(
        catalogue.titles(packVersion).get(task.subjectRef()),
        List.of(
            new Detail("requirement", task.subjectRef()),
            new Detail("cause", task.payload().path("source").asString()),
            new Detail("source", "ai"),
            new Detail("reason", task.payload().path("untrustedReason").asString())));
  }

  @Override
  public void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy) {
    // Acknowledgement only; the review module records the decision and audits it.
  }
}
