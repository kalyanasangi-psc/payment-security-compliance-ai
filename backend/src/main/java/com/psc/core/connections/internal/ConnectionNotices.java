package com.psc.core.connections.internal;

import com.psc.core.connections.internal.persistence.ConnectionStore;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.security.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The administrators are told about a connection that paused after three failures. */
@Component
class ConnectionNotices implements NoticeSource {

  private final ConnectionStore store;
  private final Members members;

  ConnectionNotices(ConnectionStore store, Members members) {
    this.store = store;
    this.members = members;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of("connection");
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    UUID id = UUID.fromString(event.subjectId());
    return members.administrators().stream()
        .map(a -> new Notice(a.userId(), NoticeKind.CONNECTION_PAUSED, id, null, null, null))
        .toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return member.tenantWide() && member.roles().contains(Role.ORG_ADMIN)
        ? store.paused(subjectIds)
        : Set.of();
  }
}
