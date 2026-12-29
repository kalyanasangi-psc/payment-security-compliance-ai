package com.psc.core.notification.internal;

import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.security.Role;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Security notices about keys: a suspended key is told to its owner, a request to replace keys to
 * the company's administrators, who decide it.
 */
@Component
class AccountNotices implements NoticeSource {

  private static final String KEY = "webauthn_credential";
  private static final String RECOVERY = "recovery_request";

  private final Members members;

  AccountNotices(Members members) {
    this.members = members;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of(KEY, RECOVERY);
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    UUID id = UUID.fromString(event.subjectId());
    if (KEY.equals(event.subjectKind())) {
      // A key is readable by its owner only (V3), so its owner is the one fact taken from the
      // event.
      return event.relatedIds().stream()
          .limit(1)
          .map(owner -> notice(UUID.fromString(owner), NoticeKind.KEY_SUSPENDED, id))
          .toList();
    }
    return members
        .openRecoveryRequester(id)
        .map(requester ->
            members.administrators().stream()
                .map(Member::userId)
                .filter(admin -> !admin.equals(requester))
                .map(admin -> notice(admin, NoticeKind.RECOVERY_REQUESTED, id))
                .toList())
        .orElse(List.of());
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    if (kind == NoticeKind.KEY_SUSPENDED) {
      return subjectIds;
    }
    if (!member.tenantWide() || !member.roles().contains(Role.ORG_ADMIN)) {
      return Set.of();
    }
    return subjectIds.stream()
        .filter(id -> members.openRecoveryRequester(id).isPresent())
        .collect(Collectors.toSet());
  }

  private static Notice notice(UUID recipient, NoticeKind kind, UUID subject) {
    return new Notice(recipient, kind, subject, null, null, null);
  }
}
