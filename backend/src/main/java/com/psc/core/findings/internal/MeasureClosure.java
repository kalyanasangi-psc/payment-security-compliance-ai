package com.psc.core.findings.internal;

import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.findings.internal.persistence.RemediationStore;
import com.psc.core.findings.internal.persistence.RemediationStore.Measure;
import com.psc.core.findings.internal.persistence.RemediationStore.Submission;
import com.psc.core.identityaccess.Members;
import com.psc.core.review.ReviewOutcomes.Detail;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.transition.ClosureEvidence;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link ClosureEvidence} from the measures: what was reported, who is involved, the decision. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class MeasureClosure implements ClosureEvidence {

  private final RemediationStore store;
  private final EvidenceDirectory evidence;
  private final Members members;
  private final Outbox outbox;

  MeasureClosure(
      RemediationStore store, EvidenceDirectory evidence, Members members, Outbox outbox) {
    this.store = store;
    this.evidence = evidence;
    this.members = members;
    this.outbox = outbox;
  }

  @Override
  public Optional<Report> reported(UUID versionId, String requirementId) {
    return store
        .open(versionId, requirementId)
        .filter(m -> "closure_submitted".equals(m.status()))
        .flatMap(m ->
            store
                .submission(versionId, requirementId, null)
                .map(s ->
                    new Report(
                        m.openedAt(),
                        s.reportedAt(),
                        Set.copyOf(m.proof()),
                        failedOtherThan(m.proof(), versionId, requirementId),
                        s.reviewId())));
  }

  /** Naming evidence again gives it another chance. */
  private Set<UUID> failedOtherThan(List<UUID> named, UUID versionId, String requirementId) {
    Set<UUID> failed = new HashSet<>(store.failedProof(versionId, requirementId));
    named.forEach(failed::remove);
    return failed;
  }

  @Override
  public Optional<Repair> repair(UUID versionId, String requirementId) {
    return store
        .repairedSince(versionId, requirementId)
        .map(since -> new Repair(since, store.failedProof(versionId, requirementId)));
  }

  @Override
  public boolean tracked(UUID versionId, String requirementId) {
    return store.open(versionId, requirementId).isPresent();
  }

  @Override
  public Set<UUID> involved(UUID versionId, String requirementId) {
    return store.open(versionId, requirementId).map(m -> Set.copyOf(m.involved())).orElse(Set.of());
  }

  @Override
  public List<Detail> describe(UUID versionId, String requirementId, UUID reviewId) {
    Optional<Submission> report = store.submission(versionId, requirementId, reviewId);
    if (report.isEmpty()) {
      return List.of();
    }
    Measure m = store.find(report.get().remediationId()).orElseThrow();
    List<Detail> details = new ArrayList<>();
    details.add(new Detail("measure", m.id().toString()));
    details.add(new Detail("recommendation", m.plan().recommendation()));
    details.add(new Detail("security_impact", m.plan().securityImpact()));
    details.add(new Detail("components", String.join(", ", m.plan().affectedComponents())));
    details.add(new Detail("retest_required", m.plan().retestRequired() ? "yes" : "no"));
    details.add(new Detail("measure_opened", m.openedAt().toInstant().toString()));
    String owner = members.emails(Set.of(m.plan().ownerUserId())).get(m.plan().ownerUserId());
    if (owner != null) {
      details.add(new Detail("responsible", owner));
    }
    for (EvidenceDirectory.Item item : evidence.accepted(versionId)) {
      if (!item.requirementId().equals(requirementId) || !item.receivedAt().isAfter(m.openedAt())) {
        continue;
      }
      // Files that were handed in but not named matter as well: they may say the opposite.
      String name = report.get().evidenceIds().contains(item.evidenceId()) ? "proof" : "not_named";
      details.add(new Detail(item.read() ? name : name + "_unread", item.fileName()));
      if (item.answeredAgain()) {
        details.add(new Detail("answers_changed", item.fileName()));
      }
    }
    return details;
  }

  @Override
  public void decided(
      UUID versionId, String requirementId, boolean accepted, String comment, UUID decidedBy) {
    Optional<Measure> open = store.open(versionId, requirementId);
    if (open.isEmpty()) {
      // A report from before there were measures; it can only be rejected (G11 finds no proof).
      return;
    }
    Measure m = store.lock(open.get().id()).orElseThrow();
    store.decide(m.id(), accepted, decidedBy);
    store.event(
        m.id(),
        versionId,
        accepted ? "accepted" : "rejected",
        "{}",
        m.proof(),
        comment == null || comment.isBlank() ? null : comment,
        decidedBy);
    if (accepted) {
      outbox.append(
          "remediation.completed",
          "remediation",
          m.id().toString(),
          List.of(m.assessmentId().toString()));
    }
  }
}
