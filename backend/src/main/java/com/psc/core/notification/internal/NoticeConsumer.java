package com.psc.core.notification.internal;

import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.notification.NoticeSource.Notice;
import com.psc.core.notification.internal.persistence.EmailStore;
import com.psc.core.notification.internal.persistence.NotificationStore;
import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Turns domain events into notices and emails. The subject's owner says from its current state whom
 * to tell; every recipient is then checked here, in one place, as an active member who may open the
 * subject now.
 */
@Component
class NoticeConsumer implements EventConsumer {

  static final String NAME = "notification";

  static final Set<String> EVENTS =
      Set.of(
          "review.created",
          "review.decided",
          "evidence_request.assigned",
          "evidence.refused",
          "remediation.assigned",
          "agent_run.stopped",
          "quota.level_reached",
          "connection.paused",
          "assessment.look_again",
          "assessor_note.added",
          "reminder.due_soon",
          "reminder.overdue",
          "webauthn_credential.suspended",
          "step_up_recovery.requested",
          "membership.granted");

  private final NoticeSources sources;
  private final Members members;
  private final NotificationStore store;
  private final EmailStore emails;
  private final boolean emailEnabled;

  NoticeConsumer(
      NoticeSources sources,
      Members members,
      NotificationStore store,
      EmailStore emails,
      @Value("${psc.notification.email.enabled:false}") boolean emailEnabled) {
    this.sources = sources;
    this.members = members;
    this.store = store;
    this.emails = emails;
    this.emailEnabled = emailEnabled;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public Set<String> eventTypes() {
    return EVENTS;
  }

  @Override
  public void handle(EventEnvelope event) {
    if ("membership.granted".equals(event.eventType())) {
      if (emailEnabled && "invitation".equals(event.subjectKind())) {
        id(event).ifPresent(emails::queueInvitation);
      }
      return;
    }
    Optional<NoticeSource> source = sources.of(event.subjectKind());
    if (source.isEmpty() || id(event).isEmpty()) {
      return;
    }
    List<Notice> notices = source.get().notices(event);
    Set<UUID> told = new HashSet<>();
    for (Notice notice : notices) {
      if (told.add(notice.recipient()) && mayBeTold(source.get(), notice)) {
        tell(event, notice);
      }
    }
  }

  private boolean mayBeTold(NoticeSource source, Notice notice) {
    Optional<Member> member = members.activeMember(notice.recipient());
    return member.isPresent()
        && source
            .current(member.get(), notice.kind(), Set.of(notice.subjectId()))
            .contains(notice.subjectId());
  }

  private void tell(EventEnvelope event, Notice notice) {
    boolean written = store.insert(event.eventId(), event.subjectKind(), notice);
    if (written && emailEnabled) {
      NoticeKind kind = notice.kind();
      if (kind.security()) {
        emails.queue(notice.recipient(), kind);
      } else if (store.wantsEmail(notice.recipient(), kind)) {
        emails.queueUnlessRecent(notice.recipient(), kind);
      }
    }
  }

  private static Optional<UUID> id(EventEnvelope event) {
    try {
      return Optional.of(UUID.fromString(event.subjectId()));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
