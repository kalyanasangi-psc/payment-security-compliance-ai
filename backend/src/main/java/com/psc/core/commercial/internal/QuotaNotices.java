package com.psc.core.commercial.internal;

import com.psc.core.commercial.internal.persistence.QuotaStore;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.security.Role;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The administrators are told about a limit while it is nearly or fully used. */
@Component
class QuotaNotices implements NoticeSource {

  private final QuotaStore store;
  private final Members members;

  QuotaNotices(QuotaStore store, Members members) {
    this.store = store;
    this.members = members;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of(QuotaService.SUBJECT);
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    UUID id = UUID.fromString(event.subjectId());
    Optional<NoticeKind> kind = store.levelOf(id).flatMap(QuotaNotices::kind);
    return kind.stream()
        .flatMap(k ->
            members.administrators().stream()
                .map(admin -> new Notice(admin.userId(), k, id, null, null, null)))
        .toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    Set<UUID> current = new HashSet<>();
    if (member.tenantWide() && member.roles().contains(Role.ORG_ADMIN)) {
      for (UUID id : subjectIds) {
        if (store.levelOf(id).flatMap(QuotaNotices::kind).filter(kind::equals).isPresent()) {
          current.add(id);
        }
      }
    }
    return current;
  }

  private static Optional<NoticeKind> kind(int level) {
    return switch (level) {
      case 80 -> Optional.of(NoticeKind.LIMIT_NEAR);
      case 100 -> Optional.of(NoticeKind.LIMIT_REACHED);
      default -> Optional.empty();
    };
  }
}
