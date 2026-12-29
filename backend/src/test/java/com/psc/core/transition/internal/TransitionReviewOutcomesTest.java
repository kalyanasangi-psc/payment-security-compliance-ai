package com.psc.core.transition.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.CurrentStatus;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Approving a verification escalation or finding acceptance cites the evidence of the escalated
 * proposal (review 1.5b re-review item 1), loaded for the task's version and requirement only.
 */
class TransitionReviewOutcomesTest {

  @Test
  void approvalCarriesTheEscalatedProposalsEvidence() {
    TransitionService transitions = mock(TransitionService.class);
    VersionLookup versions = mock(VersionLookup.class);
    StatusStore store = mock(StatusStore.class);
    UUID versionId = UUID.randomUUID();
    UUID proposalId = UUID.randomUUID();
    UUID evidence = UUID.randomUUID();
    VersionContext version =
        new VersionContext(
            UUID.randomUUID(),
            versionId,
            1,
            UUID.randomUUID(),
            "final_review",
            false,
            UUID.randomUUID(),
            "1.0.0",
            1);
    when(versions.byId(versionId)).thenReturn(Optional.of(version));
    when(store.read(versionId, "R-1"))
        .thenReturn(
            Optional.of(
                new CurrentStatus(
                    "R-1",
                    true,
                    "applicable",
                    "partially_collected",
                    "sufficient",
                    "not_required",
                    "assessor_review_required",
                    "none",
                    "not_required",
                    3)));
    when(store.proposalEvidenceIds(proposalId, versionId, "R-1")).thenReturn(List.of(evidence));
    ObjectNode payload = JsonMapper.builder().build().createObjectNode();
    payload.put("dimension", "finding");
    payload.put("escalatedValue", "assessor_review_required");
    payload.put("proposalId", proposalId.toString());
    ReviewTasks.Task task =
        new ReviewTasks.Task(
            UUID.randomUUID(),
            version.assessmentId(),
            versionId,
            ReviewKind.FINDING_ACCEPTANCE,
            "requirement",
            "R-1",
            UUID.randomUUID(),
            payload);

    new TransitionReviewOutcomes(
            transitions,
            versions,
            store,
            mock(com.psc.core.packregistry.PackCatalogue.class),
            mock(com.psc.core.transition.ClosureEvidence.class),
            mock(com.psc.core.transition.EvidenceFacts.class),
            mock(com.psc.core.transition.Verifications.class))
        .apply(task, true, "Approved", UUID.randomUUID());

    ArgumentCaptor<Proposal> proposal = ArgumentCaptor.forClass(Proposal.class);
    verify(transitions)
        .propose(
            eq("decideReview"),
            eq(version),
            eq("R-1"),
            proposal.capture(),
            isNull(),
            any(UUID.class));
    assertThat(proposal.getValue().value()).isEqualTo("satisfied");
    assertThat(proposal.getValue().evidenceIds()).containsExactly(evidence);
  }
}
