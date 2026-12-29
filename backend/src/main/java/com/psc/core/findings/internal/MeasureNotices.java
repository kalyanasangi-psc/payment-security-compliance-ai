package com.psc.core.findings.internal;

import com.psc.core.findings.internal.persistence.RemediationStore;
import com.psc.core.findings.internal.persistence.RemediationStore.Measure;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Tells a person that they are responsible for a measure, and when it is due. */
@Component
class MeasureNotices implements NoticeSource {

  private final RemediationStore store;
  private final VersionLookup versions;

  MeasureNotices(RemediationStore store, VersionLookup versions) {
    this.store = store;
    this.versions = versions;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of("remediation");
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    NoticeKind kind =
        switch (event.eventType()) {
          case "remediation.assigned" -> NoticeKind.MEASURE_ASSIGNED;
          case "reminder.due_soon" -> NoticeKind.DUE_SOON;
          case "reminder.overdue" -> NoticeKind.OVERDUE;
          default -> null;
        };
    Measure m = store.find(UUID.fromString(event.subjectId())).orElse(null);
    if (kind == null || m == null || m.closed()) {
      return List.of();
    }
    UUID owner = m.plan().ownerUserId();
    // The event names who assigned it: nobody is told what they gave themselves.
    if (kind == NoticeKind.MEASURE_ASSIGNED && event.relatedIds().contains(owner.toString())) {
      return List.of();
    }
    return versions
        .byId(m.versionId())
        .map(v ->
            List.of(
                new Notice(
                    owner, kind, m.id(), v.assessmentId(), v.productId(), m.requirementId())))
        .orElse(List.of());
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return store.findAll(subjectIds).stream()
        .filter(m -> !m.closed() && m.plan().ownerUserId().equals(member.userId()))
        .filter(m ->
            versions
                .byId(m.versionId())
                .map(VersionContext::productId)
                .filter(member::canAccessProduct)
                .isPresent())
        .map(Measure::id)
        .collect(Collectors.toSet());
  }
}
