package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore.Request;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Upload;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Tells a person that evidence was requested from them, is due, or that their file was refused. */
@Component
class EvidenceNotices implements NoticeSource {

  private static final String REQUEST = "evidence_request";
  private static final String UPLOAD = "evidence_upload";

  private final EvidenceRequestStore requests;
  private final EvidenceStore uploads;
  private final VersionLookup versions;

  EvidenceNotices(EvidenceRequestStore requests, EvidenceStore uploads, VersionLookup versions) {
    this.requests = requests;
    this.uploads = uploads;
    this.versions = versions;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of(REQUEST, UPLOAD);
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    UUID id = UUID.fromString(event.subjectId());
    if (UPLOAD.equals(event.subjectKind())) {
      return uploads.findUpload(id).filter(EvidenceNotices::refused).stream()
          .map(u ->
              notice(
                  u.uploadedBy(), NoticeKind.FILE_REFUSED, id, u.versionId(), u.requirementIds()))
          .flatMap(Optional::stream)
          .toList();
    }
    NoticeKind kind =
        switch (event.eventType()) {
          case "reminder.due_soon" -> NoticeKind.DUE_SOON;
          case "reminder.overdue" -> NoticeKind.OVERDUE;
          default -> NoticeKind.EVIDENCE_REQUESTED;
        };
    return requests.find(id).stream()
        // The event names who asked: nobody is told that they asked themselves.
        .filter(r ->
            kind != NoticeKind.EVIDENCE_REQUESTED
                || !event.relatedIds().contains(r.ownerUserId().toString()))
        .map(r -> notice(r.ownerUserId(), kind, id, r.versionId(), r.requirementIds()))
        .flatMap(Optional::stream)
        .toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    Map<UUID, UUID> versionOf = new HashMap<>();
    if (kind == NoticeKind.FILE_REFUSED) {
      for (Upload u : uploads.findUploads(subjectIds)) {
        if (refused(u) && u.uploadedBy().equals(member.userId())) {
          versionOf.put(u.id(), u.versionId());
        }
      }
    } else {
      for (Request r : requests.findAll(subjectIds)) {
        if (!"collected".equals(r.status()) && r.ownerUserId().equals(member.userId())) {
          versionOf.put(r.id(), r.versionId());
        }
      }
    }
    Map<UUID, Boolean> accessible = new HashMap<>();
    Set<UUID> current = new HashSet<>();
    versionOf.forEach((id, version) -> {
      if (accessible.computeIfAbsent(
          version,
          v ->
              versions
                  .byId(v)
                  .map(VersionContext::productId)
                  .filter(member::canAccessProduct)
                  .isPresent())) {
        current.add(id);
      }
    });
    return current;
  }

  private static boolean refused(Upload u) {
    return "rejected".equals(u.stage()) || "failed".equals(u.stage());
  }

  private Optional<Notice> notice(
      UUID recipient, NoticeKind kind, UUID id, UUID versionId, List<String> requirementIds) {
    return versions
        .byId(versionId)
        .map(v ->
            new Notice(
                recipient,
                kind,
                id,
                v.assessmentId(),
                v.productId(),
                requirementIds.size() == 1 ? requirementIds.get(0) : null));
  }
}
