package com.psc.core.evidence.internal;

import com.psc.core.architecture.Architectures;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.internal.persistence.DraftStore;
import com.psc.core.evidence.internal.persistence.DraftStore.Draft;
import com.psc.core.evidence.internal.persistence.DraftStore.Head;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Drafts of documents that people prepare here (FR-EVP-05). A draft is never evidence: it has no
 * evidence record, nothing counts it, and its file is refused as an upload: here by its checksum,
 * and by the pipeline if the text of any file, uploaded or collected, still holds the label. Who
 * removes the label on purpose is not recognised (TM-83).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DraftService {

  /** What a person writes. */
  record NewDraft(
      String kind, String title, String content, List<String> requirementIds, UUID replaces) {

    NewDraft {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** {@code replacedBy} is null for the newest. */
  record DraftSummary(
      UUID draftId,
      String label,
      String kind,
      String title,
      List<String> requirementIds,
      String createdBy,
      boolean mine,
      String createdAt,
      UUID replaces,
      UUID replacedBy) {

    DraftSummary {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  record DraftView(
      UUID draftId,
      UUID assessmentId,
      String label,
      String kind,
      String title,
      String content,
      List<String> requirementIds,
      String createdBy,
      boolean mine,
      String createdAt,
      UUID replaces,
      UUID replacedBy) {

    DraftView {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** A text to start from; nothing is stored. */
  record Outline(String label, String kind, String content) {}

  private final DraftStore store;
  private final VersionLookup versions;
  private final CoreTransitions transitions;
  private final Architectures architectures;
  private final CustomerFacts facts;
  private final PackCatalogue packs;
  private final WrittenTexts texts;
  private final Members members;
  private final AuditLog audit;

  DraftService(
      DraftStore store,
      VersionLookup versions,
      CoreTransitions transitions,
      Architectures architectures,
      CustomerFacts facts,
      PackCatalogue packs,
      WrittenTexts texts,
      Members members,
      AuditLog audit) {
    this.store = store;
    this.versions = versions;
    this.transitions = transitions;
    this.architectures = architectures;
    this.facts = facts;
    this.packs = packs;
    this.texts = texts;
    this.members = members;
    this.audit = audit;
  }

  /** Also for a repeated request, whose stored answer would skip the checks inside. */
  VersionContext requireVisible(UUID assessmentId) {
    return EvidenceService.visible(versions.current(assessmentId).orElse(null));
  }

  /** Of the current version, newest first, with what was replaced. */
  Page<DraftSummary> list(UUID assessmentId, Integer limit, String cursor) {
    VersionContext version = requireVisible(assessmentId);
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    List<Head> rows =
        store.page(
            version.versionId(),
            before == null ? null : before.time(),
            before == null ? null : before.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Head last = rows.get(size - 1);
      next = Cursors.encode(last.createdAt(), last.id());
    }
    Map<UUID, String> emails =
        members.emails(rows.stream().map(Head::createdBy).collect(Collectors.toSet()));
    UUID me = me();
    return new Page<>(
        rows.stream()
            .map(h ->
                new DraftSummary(
                    h.id(),
                    DraftFile.LABEL,
                    h.kind(),
                    h.title(),
                    h.requirementIds(),
                    emails.get(h.createdBy()),
                    h.createdBy().equals(me),
                    h.createdAt().toInstant().toString(),
                    h.replaces(),
                    h.replacedBy()))
            .toList(),
        next);
  }

  Map<String, Object> create(UUID assessmentId, NewDraft d) {
    VersionContext version = requireVisible(assessmentId);
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    texts.require(d.title(), d.content());
    if (!d.requirementIds().stream().allMatch(r -> transitions.tracks(version.versionId(), r))) {
      throw ApiException.rejected(
          "Unknown requirements",
          List.of(
              Map.of(
                  "code",
                  "UNKNOWN_REQUIREMENT",
                  "message",
                  "A requirement is not assessed in this assessment version")));
    }
    if (d.replaces() != null && !store.exists(version.versionId(), d.kind(), d.replaces())) {
      throw ApiException.notFound();
    }
    store.requireRoom(version.versionId(), me());
    UUID id = UUID.randomUUID();
    String sha256 = DraftFile.sha256(d.kind(), d.title(), d.content(), d.requirementIds());
    store.insert(
        id,
        version.versionId(),
        d.kind(),
        d.title(),
        d.content(),
        d.requirementIds(),
        sha256,
        d.replaces(),
        me());
    Map<String, String> details = new LinkedHashMap<>();
    details.put("assessmentId", assessmentId.toString());
    details.put("kind", d.kind());
    details.put("requirements", Integer.toString(d.requirementIds().size()));
    if (d.replaces() != null) {
      details.put("replaces", d.replaces().toString());
    }
    audit.record("createDraft", AuditOutcome.SUCCESS, "draft", id.toString(), details);
    return Map.of("draftId", id.toString());
  }

  DraftView view(UUID draftId) {
    Draft draft = store.find(draftId).orElseThrow(ApiException::notFound);
    VersionContext version = visible(draft);
    Head h = draft.head();
    return new DraftView(
        h.id(),
        version.assessmentId(),
        DraftFile.LABEL,
        h.kind(),
        h.title(),
        draft.content(),
        h.requirementIds(),
        members.emails(Set.of(h.createdBy())).get(h.createdBy()),
        h.createdBy().equals(me()),
        h.createdAt().toInstant().toString(),
        h.replaces(),
        h.replacedBy());
  }

  /** The same bytes each time: their checksum is how an upload of the file is recognised. */
  byte[] file(UUID draftId) {
    Draft draft = store.find(draftId).orElseThrow(ApiException::notFound);
    VersionContext version = visible(draft);
    audit.record(
        "getDraftFile",
        AuditOutcome.SUCCESS,
        "draft",
        draftId.toString(),
        Map.of("assessmentId", version.assessmentId().toString()));
    Head h = draft.head();
    return DraftFile.of(h.kind(), h.title(), draft.content(), h.requirementIds());
  }

  /** Only what people confirmed: the architecture the assessment rests on, and the facts. */
  Outline outline(UUID assessmentId, String kind) {
    VersionContext version = requireVisible(assessmentId);
    Architectures.Confirmed architecture =
        store.architecture(version.versionId()).flatMap(architectures::confirmed).orElse(null);
    return new Outline(
        DraftFile.LABEL,
        kind,
        DraftOutline.of(
            kind,
            architecture,
            architecture == null
                ? List.of()
                : architectures.components(architecture.architectureVersionId()),
            packs.discovery(version.packVersionId()).questions(),
            facts.environment(version.versionId()),
            facts.components(version.versionId())));
  }

  private VersionContext visible(Draft draft) {
    return EvidenceService.visible(versions.byId(draft.versionId()).orElse(null));
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
