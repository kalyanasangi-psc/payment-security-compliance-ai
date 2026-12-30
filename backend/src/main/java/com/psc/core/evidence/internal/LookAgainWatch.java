package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.LookAgainStore;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.events.EventScheduler;
import com.psc.core.shared.security.Role;
import com.psc.core.transition.VersionLookup;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Looks every assessment through once a day, and when evidence arrives or a shared one ends; tells
 * the assessors and compliance managers of the product what is new, once.
 */
@Component
class LookAgainWatch implements EventConsumer, NoticeSource {

  private static final int BATCH = 500;
  private static final Set<Role> TOLD = Set.of(Role.INTERNAL_ASSESSOR, Role.COMPLIANCE_MANAGER);

  private final LookAgainService service;
  private final LookAgainStore store;
  private final VersionLookup versions;
  private final Members members;

  LookAgainWatch(
      LookAgainService service, LookAgainStore store, VersionLookup versions, Members members) {
    this.service = service;
    this.store = store;
    this.versions = versions;
    this.members = members;
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.look-again.initial-delay:PT2M}",
      fixedDelayString = "${psc.look-again.interval:PT1H}")
  void announce() {
    for (int round = 0; round < 20; round++) {
      if (store.announce(BATCH) < BATCH) {
        return;
      }
    }
  }

  @Override
  public String name() {
    return "look-again";
  }

  @Override
  public Set<String> eventTypes() {
    return Set.of("assessment.watch_due", "evidence.updated");
  }

  @Override
  public void handle(EventEnvelope event) {
    UUID subject = UUID.fromString(event.subjectId());
    if ("assessment.watch_due".equals(event.eventType())) {
      service.look(subject);
      return;
    }
    Set<UUID> assessments = new TreeSet<>(service.concerned(subject));
    assessments.add(UUID.fromString(event.relatedIds().getFirst()));
    assessments.forEach(service::look);
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of("assessment");
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    UUID id = UUID.fromString(event.subjectId());
    return versions
        .current(id)
        .map(v ->
            members.activeContacts(v.productId(), TOLD).stream()
                .map(c ->
                    new Notice(
                        c.member().userId(), NoticeKind.LOOK_AGAIN, id, id, v.productId(), null))
                .toList())
        .orElse(List.of());
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return member.roles().stream().noneMatch(TOLD::contains)
        ? Set.of()
        : subjectIds.stream()
            .filter(id ->
                versions
                    .current(id)
                    .filter(v -> member.canAccess(v.productId(), v.assessmentId()))
                    .isPresent())
            .filter(service::any)
            .collect(Collectors.toSet());
  }
}
