package com.psc.core.assessors.internal;

import com.psc.core.assessors.AssessorStanding;
import com.psc.core.assessors.internal.persistence.AssessorStore;
import com.psc.core.assessors.internal.persistence.AssessorStore.Declaration;
import com.psc.core.assessors.internal.persistence.AssessorStore.Note;
import com.psc.core.assessors.internal.persistence.AssessorStore.Qualification;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Qualification, independence and notes of outside assessors. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class AssessorService implements AssessorStanding {

  /** Number and text belong together: a new wording gets a new number. */
  static final int TEXT_VERSION = 1;

  static final String TEXT =
      "I am independent of this company and of what is assessed here. I have no financial or"
          + " personal interest in the result. I did not design, build or run what is assessed, and"
          + " I did not supply any of the evidence.";

  static final int NOTES_PER_HOUR = 100;

  private static final Set<String> ASSESSORS_ONLY = Set.of("evidence_needed", "observation");
  private static final Set<Role> ASSESSORS = Set.of(Role.INTERNAL_ASSESSOR, Role.EXTERNAL_ASSESSOR);

  /** What keeps the person from signing off. */
  enum Missing {
    NOT_QUALIFIED("There is no recorded qualification for this standard"),
    QUALIFICATION_ENDED("The qualification for this standard has ended"),
    NO_DECLARATION("Independence has not been declared for this assessment"),
    OWN_EVIDENCE("Nobody signs off an assessment they supplied evidence for"),
    OUTDATED_RESULTS("Some results rest on evidence or answers that changed since"),
    UNDECIDED_RESULTS("Some requirements have no decided result yet"),
    STANDARD_WITHDRAWN("The standard's version was withdrawn or is under a warning");

    final String text;

    Missing(String text) {
      this.text = text;
    }
  }

  record QualificationView(String text, String verifiedUntil, boolean sample) {}

  record StandingView(
      QualificationView qualification,
      String declarationText,
      int declarationVersion,
      int assessmentVersionNo,
      String declaredAt,
      int undecided,
      List<String> missing) {

    StandingView {
      missing = List.copyOf(missing);
    }
  }

  record NoteView(
      UUID noteId,
      String requirementId,
      String kind,
      String text,
      String author,
      boolean mine,
      String createdAt) {}

  private record Checked(
      Qualification qualification, Declaration declaration, int undecided, List<Missing> missing) {}

  private static final Set<String> OUTDATED =
      Set.of(
          "GUARDRAIL_G12_EVIDENCE_OUTDATED",
          "GUARDRAIL_G12_EVIDENCE_REPLACED",
          "GUARDRAIL_G12_CONFIRMATION_OUTDATED");

  private final AssessorStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final RequirementStatuses statuses;
  private final Guardrails guardrails;
  private final Members members;
  private final Outbox outbox;
  private final AuditLog audit;
  private final Clock clock;

  AssessorService(
      AssessorStore store,
      VersionLookup versions,
      PackCatalogue catalogue,
      RequirementStatuses statuses,
      Guardrails guardrails,
      Members members,
      Outbox outbox,
      AuditLog audit,
      Clock clock) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.guardrails = guardrails;
    this.members = members;
    this.outbox = outbox;
    this.audit = audit;
    this.clock = clock;
  }

  StandingView standing(UUID assessmentId) {
    VersionContext version = visible(assessmentId);
    Checked c = check(version);
    Qualification q = c.qualification();
    return new StandingView(
        q == null
            ? null
            : new QualificationView(q.text(), q.verifiedUntil().toString(), q.sample()),
        TEXT,
        TEXT_VERSION,
        version.versionNo(),
        c.declaration() == null ? null : c.declaration().declaredAt().toInstant().toString(),
        c.undecided(),
        c.missing().stream().map(Missing::name).toList());
  }

  @Override
  public Standing require(VersionContext version) {
    Checked c = check(version);
    if (!c.missing().isEmpty()) {
      throw ApiException.rejected(
          "This assessment cannot be signed off",
          c.missing().stream().map(m -> Map.of("code", m.name(), "message", m.text)).toList());
    }
    Qualification q = c.qualification();
    return new Standing(q.id(), q.text(), q.verifiedUntil(), q.sample(), c.declaration().id());
  }

  private Checked check(VersionContext version) {
    UUID me = me();
    var pack = catalogue.version(version.packVersionId()).orElseThrow(ApiException::notFound);
    Qualification q = store.qualification(me, pack.packId()).orElse(null);
    Declaration declaration = store.declaration(version.versionId(), me).orElse(null);
    int undecided = store.undecided(version.versionId());
    List<Missing> missing = new ArrayList<>();
    if (q == null) {
      missing.add(Missing.NOT_QUALIFIED);
    } else if (q.withdrawn()
        || q.verifiedUntil().isBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)))) {
      missing.add(Missing.QUALIFICATION_ENDED);
    }
    if (declaration == null) {
      missing.add(Missing.NO_DECLARATION);
    }
    if (store.contributed(version, members.samePeople(Set.of(me)))) {
      missing.add(Missing.OWN_EVIDENCE);
    }
    // What completion refuses as outdated is not signed off either.
    if (guardrails.completionBlockers(version.versionId(), 0, false).stream()
        .anyMatch(b -> OUTDATED.contains(b.get("code")))) {
      missing.add(Missing.OUTDATED_RESULTS);
    }
    if (undecided > 0) {
      missing.add(Missing.UNDECIDED_RESULTS);
    }
    if (pack.defective()) {
      missing.add(Missing.STANDARD_WITHDRAWN);
    }
    return new Checked(q, declaration, undecided, missing);
  }

  /** The person confirms the text they were shown, for the version they were shown. */
  void declare(UUID assessmentId, int textVersion, int versionNo) {
    VersionContext version = visible(assessmentId);
    if (versionNo != version.versionNo()) {
      throw ApiException.conflict(
          "VERSION_CHANGED", "The assessment has a new version; look at it before you declare");
    }
    if (textVersion != TEXT_VERSION) {
      throw ApiException.conflict("TEXT_CHANGED", "The declaration has a new wording; read it");
    }
    UUID id = UUID.randomUUID();
    if (store.declare(id, version, me(), textVersion)) {
      audit.record(
          "declareIndependence",
          AuditOutcome.SUCCESS,
          "assessment_version",
          version.versionId().toString(),
          Map.of("declarationId", id.toString(), "textVersion", Integer.toString(textVersion)));
    }
  }

  // ---------- Notes ----------

  Page<NoteView> notes(UUID assessmentId, String requirementId, Integer limit, String cursor) {
    VersionContext version = visible(assessmentId);
    int size = Cursors.limit(limit);
    List<Note> rows =
        store.notes(
            version.versionId(), requirementId, Cursors.decodeLong(cursor).orElse(null), size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      next = Cursors.encode(Long.toString(rows.get(size - 1).seq()));
    }
    Map<UUID, String> emails =
        members.emails(rows.stream().map(Note::authorId).collect(Collectors.toSet()));
    UUID me = me();
    return new Page<>(
        rows.stream()
            .map(n ->
                new NoteView(
                    n.id(),
                    n.requirementId(),
                    n.kind(),
                    n.body(),
                    emails.get(n.authorId()),
                    n.authorId().equals(me),
                    n.createdAt().toInstant().toString()))
            .toList(),
        next);
  }

  Map<String, Object> addNote(UUID assessmentId, String requirementId, String kind, String text) {
    VersionContext version = visible(assessmentId);
    TenantContext context = TenantContextHolder.require();
    if (ASSESSORS_ONLY.contains(kind) && !context.hasAnyRole(ASSESSORS)) {
      throw ApiException.forbidden("FORBIDDEN", "Only assessors write notes of this kind");
    }
    if (!statuses.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    if (!DlpRuleset.packaged().clean(text).equals(text)) {
      throw new ApiException(
          HttpStatus.UNPROCESSABLE_CONTENT,
          "PROHIBITED_CONTENT",
          "The text contains data that must not be stored");
    }
    List<Map<String, String>> wording = guardrails.freeText(text);
    if (!wording.isEmpty()) {
      throw ApiException.rejected("The note uses words nobody may use here", wording);
    }
    store.lockAuthor(me());
    if (store.lastHour(me()) >= NOTES_PER_HOUR) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS, "NOTE_LIMIT", "Too many notes in the last hour");
    }
    UUID id = UUID.randomUUID();
    store.insertNote(id, version, requirementId, kind, text, me());
    audit.record(
        "addAssessorNote",
        AuditOutcome.SUCCESS,
        "assessor_note",
        id.toString(),
        Map.of(
            "assessmentId", assessmentId.toString(),
            "requirementId", requirementId,
            "kind", kind));
    outbox.append(
        "assessor_note.added", "assessor_note", id.toString(), List.of(assessmentId.toString()));
    return Map.of("noteId", id.toString());
  }

  // ---------- Helpers ----------

  private VersionContext visible(UUID assessmentId) {
    TenantContext me = TenantContextHolder.require();
    return versions
        .current(assessmentId)
        .filter(v -> me.canAccess(v.productId(), v.assessmentId()))
        .orElseThrow(ApiException::notFound);
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
