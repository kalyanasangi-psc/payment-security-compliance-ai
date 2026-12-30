package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commoncontrols.CommonControls;
import com.psc.core.commoncontrols.CommonControls.Common;
import com.psc.core.commoncontrols.CommonControls.Match;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import com.psc.core.evidence.internal.persistence.ReadingStore;
import com.psc.core.evidence.internal.persistence.ReadingStore.Source;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore.Decision;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore.NewShare;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore.Share;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore.Target;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Evidence of one standard offered to another (FR-MULTI-02/03, ADR-0035). It counts there only
 * after an assessor confirmed scope, age, method and coverage for that standard, and that
 * standard's own questions are answered separately. Nothing here changes the source assessment.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class SharedEvidenceService {

  private static final Logger LOG = LoggerFactory.getLogger(SharedEvidenceService.class);

  /** A definition of a linked assessment that looks at the same control. */
  record CommonView(
      UUID assessmentId,
      String assessmentName,
      String packId,
      String definitionId,
      String title,
      List<String> requirementIds,
      List<String> controls) {

    CommonView {
      requirementIds = List.copyOf(requirementIds);
      controls = List.copyOf(controls);
    }
  }

  record SharedView(
      UUID sharedEvidenceId,
      boolean incoming,
      UUID evidenceId,
      int evidenceVersion,
      String fileName,
      String trustLevel,
      String acceptedAt,
      String sourcePackId,
      String targetPackId,
      String definitionId,
      String title,
      List<String> requirementIds,
      List<String> controls,
      String status,
      boolean current,
      boolean mayDecide,
      Boolean scopeFits,
      Boolean ageFits,
      Boolean methodFits,
      Boolean coverageFits,
      String comment,
      String decidedAt,
      String withdrawalReason,
      String createdAt,
      String etag) {

    SharedView {
      requirementIds = List.copyOf(requirementIds);
      controls = List.copyOf(controls);
    }
  }

  private final SharedEvidenceStore store;
  private final ReadingStore readings;
  private final EvidenceRequestStore requests;
  private final CommonControls controls;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final CoreTransitions transitions;
  private final AuditLog audit;
  private final Outbox outbox;
  private final TransactionTemplate apart;

  SharedEvidenceService(
      SharedEvidenceStore store,
      ReadingStore readings,
      EvidenceRequestStore requests,
      CommonControls controls,
      VersionLookup versions,
      PackCatalogue catalogue,
      CoreTransitions transitions,
      AuditLog audit,
      Outbox outbox,
      PlatformTransactionManager transactions) {
    this.store = store;
    this.readings = readings;
    this.requests = requests;
    this.controls = controls;
    this.versions = versions;
    this.catalogue = catalogue;
    this.transitions = transitions;
    this.audit = audit;
    this.outbox = outbox;
    this.apart = new TransactionTemplate(transactions);
    this.apart.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  /** What linked assessments ask for the same controls, where the requirement expects evidence. */
  List<Match> common(VersionContext version, List<String> requirementIds, String provider) {
    List<Match> found = new ArrayList<>();
    for (Match m : controls.matches(version, requirementIds, provider)) {
      List<Common> expected =
          m.common().stream()
              .filter(c -> transitions.expectsEvidence(m.version().versionId(), c.requirementId()))
              .toList();
      if (!expected.isEmpty()) {
        found.add(
            new Match(
                m.libraryVersionId(),
                m.version(),
                m.assessmentName(),
                m.packId(),
                m.definitionId(),
                m.title(),
                expected));
      }
    }
    return found;
  }

  static CommonView view(Match m) {
    return new CommonView(
        m.version().assessmentId(),
        m.assessmentName(),
        m.packId(),
        m.definitionId(),
        m.title(),
        requirements(m),
        m.common().stream().map(Common::title).distinct().toList());
  }

  static List<String> requirements(Match m) {
    return m.common().stream().map(Common::requirementId).distinct().toList();
  }

  static List<String> controlIds(Match m) {
    return m.common().stream().map(Common::controlId).distinct().toList();
  }

  static Match require(List<Match> matches, UUID assessmentId, String definitionId) {
    return matches.stream()
        .filter(m ->
            m.version().assessmentId().equals(assessmentId)
                && m.definitionId().equals(definitionId))
        .findFirst()
        .orElseThrow(() ->
            refused(
                "NO_COMMON_CONTROL",
                "The two assessments are not linked, or they have no control in common here"));
  }

  /** A request also asks for what a linked assessment needs. */
  void addTarget(UUID requestId, Match m) {
    store.insertTarget(
        requestId,
        m.version().assessmentId(),
        m.version().versionId(),
        m.definitionId(),
        requirements(m),
        m.libraryVersionId(),
        controlIds(m));
  }

  List<SharedView> list(UUID assessmentId) {
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    boolean limited = TenantContextHolder.require().limitedToAssessments();
    return store.of(assessmentId, version.versionId(), me()).stream()
        // Where else this assessment's evidence went is not theirs to know.
        .filter(s -> !limited || s.assessmentId().equals(assessmentId))
        .map(s -> view(s, s.assessmentId().equals(assessmentId)))
        .toList();
  }

  SharedView offer(UUID evidenceId, int evidenceVersion, UUID assessmentId, String definitionId) {
    UUID me = me();
    Source source = readings.source(evidenceId).orElseThrow(ApiException::notFound);
    VersionContext from =
        EvidenceService.visible(versions.current(source.assessmentId()).orElse(null));
    EvidenceService.visible(versions.current(assessmentId).orElse(null));
    if (source.versionNo() != evidenceVersion) {
      throw ApiException.conflict(
          "EVIDENCE_SUPERSEDED", "There is a newer version of this evidence");
    }
    // What the evidence belongs to in the current version of its own assessment.
    List<String> mapped = readings.mapped(source.evidenceVersionId(), from.versionId());
    Match match = require(common(from, mapped, source.provider()), assessmentId, definitionId);
    UUID id = UUID.randomUUID();
    if (!store.insert(share(id, source, match, me))) {
      throw ApiException.conflict(
          "ALREADY_OFFERED", "This evidence is offered to or accepted in that assessment already");
    }
    record("offerEvidence", id, evidenceId, assessmentId, Map.of("definitionId", definitionId));
    return view(store.find(id, me).orElseThrow(), false);
  }

  /**
   * After the pipeline accepted a file: offers it where its request or an earlier version of it was
   * meant for. Whatever no longer fits is left out, and never stops the file itself.
   */
  void offerOn(UUID requestId, UUID evidenceId, VersionContext from, List<String> requirementIds) {
    List<NewShare> offers = new ArrayList<>();
    apart(evidenceId, null, () -> offers.addAll(due(requestId, evidenceId, from, requirementIds)));
    for (NewShare offer : offers) {
      apart(
          evidenceId,
          offer.assessmentId(),
          () -> {
            if (store.insert(offer)) {
              record(
                  "offerEvidence",
                  offer.id(),
                  evidenceId,
                  offer.assessmentId(),
                  Map.of(
                      "definitionId", offer.definitionId(),
                      "inTheNameOf", offer.offeredBy().toString()));
            }
          });
    }
  }

  private List<NewShare> due(
      UUID requestId, UUID evidenceId, VersionContext from, List<String> requirementIds) {
    List<Target> targets = store.targets(requestId, evidenceId);
    if (targets.isEmpty()) {
      return List.of();
    }
    Source source = readings.source(evidenceId).orElseThrow();
    List<Match> matches = common(from, requirementIds, source.provider());
    List<NewShare> offers = new ArrayList<>();
    for (Target t : targets) {
      matches.stream()
          .filter(m ->
              m.version().assessmentId().equals(t.assessmentId())
                  && m.definitionId().equals(t.definitionId()))
          .findFirst()
          .ifPresent(m -> offers.add(share(UUID.randomUUID(), source, m, t.offeredBy())));
    }
    return offers;
  }

  /** Taken back alone when it fails: the accepted file and the other offers stay. */
  private void apart(UUID evidenceId, UUID assessmentId, Runnable step) {
    try {
      apart.executeWithoutResult(s -> step.run());
    } catch (ApiException
        | DataAccessException
        | TransactionException
        | IllegalStateException
        | NoSuchElementException e) {
      String reason = e instanceof ApiException known ? known.code() : e.getClass().getSimpleName();
      LOG.warn("Evidence was not offered on: {}", reason);
      audit.record(
          "offerEvidence",
          AuditOutcome.FAILURE,
          "evidence",
          evidenceId.toString(),
          assessmentId == null
              ? Map.of("reason", reason)
              : Map.of("reason", reason, "assessmentId", assessmentId.toString()));
    }
  }

  SharedView decide(UUID id, String ifMatch, Decision decision) {
    UUID me = me();
    Share seen = usable(id, true, me);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow(ApiException::notFound);
    boolean all =
        decision.scopeFits()
            && decision.ageFits()
            && decision.methodFits()
            && decision.coverageFits();
    if (decision.accept() && !all) {
      throw refused("CONFIRMATION_MISSING", "Accepting needs all four confirmations");
    }
    if (!decision.accept() && (all || decision.comment() == null)) {
      throw refused("REASON_REQUIRED", "Say what does not fit, and why");
    }
    requireStorable(decision.comment());
    // Lock order as everywhere: the version, its requirement rows (sorted), then the offer.
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    TreeSet<String> requirements = new TreeSet<>(seen.requirementIds());
    requirements.forEach(r -> transitions.lock(version, r));
    Share share = locked(id, ifMatch, me);
    if (!"offered".equals(share.status())) {
      throw ApiException.conflict("ALREADY_DECIDED", "This offer is decided or withdrawn");
    }
    if (share.offeredBy().equals(me) || share.contributed()) {
      audit.recordIndependently(
          "decideSharedEvidence",
          AuditOutcome.DENIED,
          "shared_evidence",
          id.toString(),
          Map.of("reason", "SHARED_EVIDENCE_OWN"));
      throw SharedEvidenceStore.own();
    }
    if (decision.accept() && !share.current()) {
      throw SharedEvidenceStore.outdated();
    }
    if (decision.accept()) {
      requireStillCommon(share);
    }
    store.decide(id, decision, me);
    if (decision.accept()) {
      for (String requirementId : requirements) {
        transitions.recordEvidenceCollected(version, requirementId, List.of(share.evidenceId()));
      }
    }
    record(
        "decideSharedEvidence",
        id,
        share.evidenceId(),
        share.assessmentId(),
        Map.of(
            "decision", decision.accept() ? "accepted" : "refused",
            "scopeFits", String.valueOf(decision.scopeFits()),
            "ageFits", String.valueOf(decision.ageFits()),
            "methodFits", String.valueOf(decision.methodFits()),
            "coverageFits", String.valueOf(decision.coverageFits()),
            "requirements", String.join(",", requirements)));
    return view(store.find(id, me).orElseThrow(), true);
  }

  /** Ends an offer. What was accepted no longer counts, unless the assessment is closed. */
  SharedView withdraw(UUID id, String ifMatch, String reason) {
    UUID me = me();
    Share seen = usable(id, false, me);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow(ApiException::notFound);
    requireStorable(reason);
    boolean closed = versions.lockShared(version.versionId());
    TreeSet<String> requirements = new TreeSet<>(seen.requirementIds());
    if (!closed) {
      requirements.forEach(r -> transitions.lock(version, r));
    }
    Share share = locked(id, ifMatch, me);
    boolean accepted = "accepted".equals(share.status());
    if (!accepted && !"offered".equals(share.status())) {
      throw ApiException.conflict("ALREADY_DECIDED", "This offer is refused or withdrawn");
    }
    store.withdraw(id, reason, me);
    List<String> reopened = new ArrayList<>();
    if (accepted && !closed) {
      Set<String> requested =
          requests.open(version.versionId()).stream()
              .flatMap(r -> r.requirementIds().stream())
              .collect(Collectors.toSet());
      for (String requirementId : requirements) {
        if (transitions.recordEvidenceWithdrawn(
            version, requirementId, requested.contains(requirementId))) {
          reopened.add(requirementId);
        }
      }
    }
    if (accepted) {
      // Looked through now rather than at the next daily look.
      outbox.append(
          "assessment.watch_due", "assessment", share.assessmentId().toString(), List.of());
    }
    record(
        "withdrawSharedEvidence",
        id,
        share.evidenceId(),
        share.assessmentId(),
        Map.of(
            "previousStatus", share.status(),
            "versionClosed", String.valueOf(closed),
            "reopened", String.join(",", reopened)));
    return view(store.find(id, me).orElseThrow(), true);
  }

  /** What the library in use says now, not what it said when the evidence was offered. */
  private void requireStillCommon(Share share) {
    if (!controls.linked(share.sourceAssessmentId()).contains(share.assessmentId())) {
      throw SharedEvidenceStore.outdated();
    }
    VersionContext from = versions.byId(share.sourceVersionId()).orElseThrow();
    Source source = readings.source(share.evidenceId()).orElseThrow();
    Match match =
        require(
            controls.matches(
                from,
                readings.mapped(share.evidenceVersionId(), from.versionId()),
                source.provider()),
            share.assessmentId(),
            share.definitionId());
    Set<String> still =
        match.common().stream()
            .filter(c -> share.controlIds().contains(c.controlId()))
            .map(Common::requirementId)
            .collect(Collectors.toSet());
    if (!still.containsAll(share.requirementIds())) {
      throw refused("NO_COMMON_CONTROL", "The control library in use no longer connects the two");
    }
  }

  private Share locked(UUID id, String ifMatch, UUID me) {
    Share share = store.lock(id, me).orElseThrow(ApiException::notFound);
    if (!etag(share).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED,
          "PRECONDITION_FAILED",
          "The offer changed since it was read");
    }
    return share;
  }

  /** An offer of a product the caller may see; {@code open}: only one that can be decided. */
  private Share usable(UUID id, boolean open, UUID me) {
    Share share = store.find(id, me).orElseThrow(ApiException::notFound);
    VersionContext version = EvidenceService.visible(versions.byId(share.versionId()).orElse(null));
    if (open && version.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    return share;
  }

  private static NewShare share(UUID id, Source source, Match m, UUID by) {
    return new NewShare(
        id,
        source.evidenceId(),
        source.evidenceVersionId(),
        source.assessmentId(),
        m.version().assessmentId(),
        m.version().versionId(),
        m.definitionId(),
        requirements(m),
        m.libraryVersionId(),
        controlIds(m),
        by);
  }

  private SharedView view(Share s, boolean incoming) {
    Optional<PackCatalogue.Pinned> target = pinned(s.versionId());
    return new SharedView(
        s.id(),
        incoming,
        s.evidenceId(),
        s.versionNo(),
        s.fileName(),
        s.trustLevel(),
        s.acceptedAt().toInstant().toString(),
        // Whoever sees only this assessment does not learn which standards the company has beside
        // it.
        TenantContextHolder.require().limitedToAssessments()
            ? null
            : pinned(s.sourceVersionId()).map(p -> p.version().packId()).orElse(null),
        target.map(p -> p.version().packId()).orElse(null),
        s.definitionId(),
        // A list stays readable when the pack fails its check; its titles are then missing.
        target
            .filter(p -> !p.integrityFailed())
            .flatMap(p ->
                catalogue.evidenceDefinitions(p.version().versionId()).stream()
                    .filter(d -> d.definitionId().equals(s.definitionId()))
                    .map(EvidenceDefinition::title)
                    .findFirst())
            .orElse(null),
        s.requirementIds(),
        controls.titles(s.libraryVersionId(), s.controlIds()),
        s.status(),
        s.current(),
        !s.offeredBy().equals(me()) && !s.contributed(),
        s.scopeFits(),
        s.ageFits(),
        s.methodFits(),
        s.coverageFits(),
        s.comment(),
        s.decidedAt() == null ? null : s.decidedAt().toInstant().toString(),
        s.withdrawalReason(),
        s.createdAt().toInstant().toString(),
        etag(s));
  }

  private Optional<PackCatalogue.Pinned> pinned(UUID versionId) {
    return versions.byId(versionId).flatMap(v -> catalogue.pinned(v.packVersionId()));
  }

  private static String etag(Share s) {
    return "\"se-" + s.rowVersion() + "\"";
  }

  private static void requireStorable(String text) {
    if (text != null && !DlpRuleset.packaged().scrub(text).equals(text)) {
      throw refused("PROHIBITED_CONTENT", "The text contains data that must not be stored");
    }
  }

  private void record(
      String action, UUID id, UUID evidenceId, UUID assessmentId, Map<String, String> more) {
    Map<String, String> details = new java.util.LinkedHashMap<>(more);
    details.put("evidenceId", evidenceId.toString());
    details.put("assessmentId", assessmentId.toString());
    audit.record(action, AuditOutcome.SUCCESS, "shared_evidence", id.toString(), details);
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static ApiException refused(String code, String message) {
    return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
  }
}
