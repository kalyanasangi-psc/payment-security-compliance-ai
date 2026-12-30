package com.psc.core.assessors.internal;

import com.psc.core.assessors.internal.persistence.AssessorStore;
import com.psc.core.assessors.internal.persistence.AssessorStore.Note;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.security.Role;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** An assessor's note goes to the compliance managers; their answer goes to the assessors. */
@Component
class NoteNotices implements NoticeSource {

  static final String SUBJECT = "assessor_note";

  private static final Set<Role> MANAGERS = Set.of(Role.COMPLIANCE_MANAGER);
  private static final Set<Role> ASSESSORS = Set.of(Role.EXTERNAL_ASSESSOR);

  private final AssessorStore store;
  private final VersionLookup versions;
  private final Members members;

  NoteNotices(AssessorStore store, VersionLookup versions, Members members) {
    this.store = store;
    this.versions = versions;
    this.members = members;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of(SUBJECT);
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    Note note = store.note(UUID.fromString(event.subjectId())).orElse(null);
    Optional<VersionContext> version =
        note == null ? Optional.empty() : versions.byId(note.versionId());
    if (version.isEmpty()) {
      return List.of();
    }
    VersionContext v = version.get();
    boolean byManager =
        members.activeContacts(v.productId(), v.assessmentId(), MANAGERS).stream()
            .anyMatch(c -> c.member().userId().equals(note.authorId()));
    return members
        .activeContacts(v.productId(), v.assessmentId(), byManager ? ASSESSORS : MANAGERS)
        .stream()
        .filter(c -> !c.member().userId().equals(note.authorId()))
        .map(c ->
            new Notice(
                c.member().userId(),
                NoticeKind.ASSESSOR_NOTE,
                note.id(),
                v.assessmentId(),
                v.productId(),
                note.requirementId()))
        .toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return subjectIds.stream()
        .filter(id ->
            store
                .note(id)
                .flatMap(n -> versions.byId(n.versionId()))
                .filter(v -> member.canAccess(v.productId(), v.assessmentId()))
                .isPresent())
        .collect(Collectors.toSet());
  }
}
