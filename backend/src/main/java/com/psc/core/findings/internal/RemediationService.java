package com.psc.core.findings.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.findings.GapClass;
import com.psc.core.findings.Remediations;
import com.psc.core.findings.internal.persistence.RemediationStore;
import com.psc.core.findings.internal.persistence.RemediationStore.Event;
import com.psc.core.findings.internal.persistence.RemediationStore.Measure;
import com.psc.core.findings.internal.persistence.RemediationStore.Plan;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.AiSuggestions;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.MeasureTransitions;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.TestRecords;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Gaps, and the measures that fix them (FR-GAP-01/02/03), in the caller's scope. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class RemediationService implements Remediations {

  /** Who sees every gap and measure of their products; others see the measures assigned to them. */
  static final Set<Role> SEE_ALL =
      Set.of(
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR,
          Role.READONLY_AUDITOR);

  static final Set<Role> MAY_CHANGE =
      Set.of(Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.PRODUCT_OWNER);

  /** Who may upload the proof, and so may be responsible; the same roles as createUpload. */
  static final Set<Role> MAY_OWN =
      Set.of(
          Role.ORG_ADMIN,
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.EVIDENCE_CONTRIBUTOR,
          Role.INTERNAL_ASSESSOR);

  private static final Pattern FINDING_ID =
      Pattern.compile(
          "^([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}):([A-Za-z0-9][A-Za-z0-9._:-]{0,127})$");

  /** The state of the measure that tracks a gap. */
  record Tracking(
      UUID remediationId,
      String status,
      String priority,
      String owner,
      LocalDate dueDate,
      boolean overdue) {}

  record FindingView(
      String findingId,
      String requirementId,
      String title,
      String gapClass,
      boolean fixable,
      boolean critical,
      String applicability,
      String status,
      boolean humanAccepted,
      String rationale,
      List<UUID> evidenceIds,
      String label,
      Tracking remediation) {

    FindingView {
      evidenceIds = List.copyOf(evidenceIds);
    }
  }

  /** {@code counts}: gaps per class, over all pages. */
  record Findings(
      List<FindingView> items,
      String nextCursor,
      Map<String, Integer> counts,
      boolean mayCreateRemediation) {

    Findings {
      items = List.copyOf(items);
      counts = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(counts));
    }
  }

  record RemediationView(
      UUID remediationId,
      String findingId,
      UUID assessmentId,
      String requirementId,
      String title,
      String gapClass,
      String recommendation,
      String securityImpact,
      String priority,
      List<String> affectedComponents,
      UUID ownerUserId,
      String owner,
      boolean ownedByMe,
      LocalDate dueDate,
      boolean overdue,
      boolean retestRequired,
      String status,
      boolean carriedOver,
      boolean versionClosed,
      boolean mayChange,
      boolean mayReport,
      String openedAt,
      String closedAt,
      String etag) {

    RemediationView {
      affectedComponents = List.copyOf(affectedComponents);
    }
  }

  /** Evidence handed in since the measure opened; {@code named}: the last report named it. */
  record ProofView(
      UUID evidenceId, String fileName, String receivedAt, boolean read, boolean named) {}

  record EventView(String kind, Map<String, String> changes, String comment, String by, String at) {

    EventView {
      changes = Map.copyOf(changes);
    }
  }

  record ExpectedEvidence(String definitionId, String title) {}

  /**
   * A test that has to be done again before the fix can be accepted.
   *
   * @param done a run began after the measure opened and has a result
   * @param named the last report named that result as proof
   * @param testPlanId the permitted plan it can be started from, or null
   */
  record RetestView(
      String testId, String objective, boolean done, boolean named, UUID testPlanId) {}

  /**
   * A measure with its proof and history.
   *
   * @param expectedEvidence what the pack asks for to show that the requirement is met
   * @param needsSystemEvidence a rule wants evidence straight from a system, which nobody can
   *     upload; the fix can be reported but not accepted
   */
  record RemediationDetail(
      RemediationView remediation,
      List<ExpectedEvidence> expectedEvidence,
      List<String> retestProcedures,
      boolean needsSystemEvidence,
      List<RetestView> testsAgain,
      List<ProofView> proof,
      List<EventView> history) {

    RemediationDetail {
      expectedEvidence = List.copyOf(expectedEvidence);
      retestProcedures = List.copyOf(retestProcedures);
      testsAgain = List.copyOf(testsAgain);
      proof = List.copyOf(proof);
      history = List.copyOf(history);
    }
  }

  record OwnerView(UUID userId, String email) {}

  /** The changes of a PATCH; null = unchanged. */
  record Changes(
      String recommendation,
      String securityImpact,
      String priority,
      List<String> affectedComponents,
      UUID ownerUserId,
      LocalDate dueDate,
      Boolean retestRequired,
      String status) {}

  private final RemediationStore store;
  private final VersionLookup versions;
  private final RequirementStatuses statuses;
  private final TestRecords tests;
  private final MeasureTransitions transitions;
  private final Guardrails guardrails;
  private final PackCatalogue catalogue;
  private final EvidenceDirectory evidence;
  private final AiSuggestions suggestions;
  private final Members members;
  private final AuditLog audit;
  private final Outbox outbox;
  private final JsonMapper json;

  RemediationService(
      RemediationStore store,
      VersionLookup versions,
      RequirementStatuses statuses,
      TestRecords tests,
      MeasureTransitions transitions,
      Guardrails guardrails,
      PackCatalogue catalogue,
      EvidenceDirectory evidence,
      AiSuggestions suggestions,
      Members members,
      AuditLog audit,
      Outbox outbox,
      JsonMapper json) {
    this.store = store;
    this.versions = versions;
    this.statuses = statuses;
    this.tests = tests;
    this.transitions = transitions;
    this.guardrails = guardrails;
    this.catalogue = catalogue;
    this.evidence = evidence;
    this.suggestions = suggestions;
    this.members = members;
    this.audit = audit;
    this.outbox = outbox;
    this.json = json;
  }

  // ---------- Gaps ----------

  Findings findings(UUID assessmentId, Integer limit, String cursor) {
    VersionContext version = visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    String after = Cursors.decode(cursor).orElse(null);
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (GapClass c : GapClass.values()) {
      counts.put(c.code(), 0);
    }
    List<Map<String, Object>> gaps = new ArrayList<>();
    boolean started = after == null;
    for (Map<String, Object> status : statuses.export(version.versionId(), version.versionNo())) {
      Optional<GapClass> gap = GapClass.of(status);
      gap.ifPresent(g -> counts.merge(g.code(), 1, Integer::sum));
      if (started && gap.isPresent() && gaps.size() <= size) {
        gaps.add(status);
      }
      // A requirement that is no gap any more still marks the place.
      started = started || status.get("requirementId").equals(after);
    }
    String next = null;
    if (gaps.size() > size) {
      gaps = gaps.subList(0, size);
      next = Cursors.encode(String.valueOf(gaps.get(size - 1).get("requirementId")));
    }
    Map<String, String> titles = catalogue.titles(version.packVersionId());
    Map<String, RequirementStatuses.Conclusion> conclusions =
        statuses.conclusions(version.versionId());
    Map<String, Measure> open =
        store.all(version.versionId()).stream()
            .filter(m -> !m.closed())
            .collect(Collectors.toMap(Measure::requirementId, m -> m));
    Map<UUID, String> emails = owners(open.values());
    return new Findings(
        gaps.stream()
            .map(s ->
                finding(
                    version,
                    s,
                    titles,
                    conclusions.get(String.valueOf(s.get("requirementId"))),
                    open.get(String.valueOf(s.get("requirementId"))),
                    emails))
            .toList(),
        next,
        counts,
        !version.immutable() && TenantContextHolder.require().hasAnyRole(MAY_CHANGE));
  }

  private static FindingView finding(
      VersionContext version,
      Map<String, Object> status,
      Map<String, String> titles,
      RequirementStatuses.Conclusion conclusion,
      Measure measure,
      Map<UUID, String> emails) {
    String requirementId = String.valueOf(status.get("requirementId"));
    GapClass gap = GapClass.of(status).orElseThrow();
    return new FindingView(
        findingId(version.versionId(), requirementId),
        requirementId,
        titles.get(requirementId),
        gap.code(),
        gap.fixable(),
        Boolean.TRUE.equals(status.get("critical")),
        String.valueOf(status.get("applicability")),
        String.valueOf(status.get("finding")),
        status.get("humanAcceptance") != null,
        conclusion == null ? null : conclusion.rationale(),
        conclusion == null ? List.of() : conclusion.evidenceIds(),
        "internal_readiness",
        measure == null
            ? null
            : new Tracking(
                measure.id(),
                measure.status(),
                measure.plan().priority(),
                emails.get(measure.plan().ownerUserId()),
                measure.plan().dueDate(),
                overdue(measure)));
  }

  /** Whom {@link #requireOwner} accepts for this assessment. */
  List<OwnerView> owners(UUID assessmentId) {
    VersionContext version = visible(versions.current(assessmentId).orElse(null));
    return members.activeContacts(version.productId(), MAY_OWN).stream()
        .filter(c -> c.member().canAccessProduct(version.productId()))
        .map(c -> new OwnerView(c.member().userId(), c.email()))
        .toList();
  }

  // ---------- Measures ----------

  Page<RemediationView> list(UUID assessmentId, Integer limit, String cursor) {
    TenantContext me = TenantContextHolder.require();
    VersionContext version = visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    Cursors.DateKey after = Cursors.decodeDateKey(cursor).orElse(null);
    List<Measure> rows =
        store.page(
            version.versionId(),
            me.hasAnyRole(SEE_ALL) ? null : me.userId().orElseThrow(ApiException::unauthorized),
            after == null ? null : after.date(),
            after == null ? null : after.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Measure last = rows.get(size - 1);
      next = Cursors.encode(last.plan().dueDate() + "|" + last.id());
    }
    Map<String, String> titles = catalogue.titles(version.packVersionId());
    Map<UUID, String> emails = owners(rows);
    return new Page<>(rows.stream().map(m -> view(m, version, titles, emails)).toList(), next);
  }

  RemediationDetail get(UUID id) {
    Measure m = usable(id);
    VersionContext version = versions.byId(m.versionId()).orElseThrow();
    List<Event> events = store.events(id);
    Set<UUID> people = new HashSet<>();
    people.add(m.plan().ownerUserId());
    List<Map<String, String>> changes = new ArrayList<>();
    for (Event e : events) {
      people.add(e.actor());
      Map<String, String> changed = new HashMap<>();
      json.readTree(e.changesJson())
          .properties()
          .forEach(c -> changed.put(c.getKey(), c.getValue().asString("")));
      if (changed.containsKey("ownerUserId")) {
        people.add(UUID.fromString(changed.get("ownerUserId")));
      }
      changes.add(changed);
    }
    Map<UUID, String> emails = members.emails(people);
    List<EventView> history = new ArrayList<>();
    for (int i = 0; i < events.size(); i++) {
      Map<String, String> changed = changes.get(i);
      String owner = changed.remove("ownerUserId");
      if (owner != null) {
        changed.put("owner", emails.getOrDefault(UUID.fromString(owner), ""));
      }
      Event e = events.get(i);
      history.add(
          new EventView(
              e.kind(),
              changed,
              e.comment(),
              emails.get(e.actor()),
              e.createdAt().toInstant().toString()));
    }
    boolean readable =
        catalogue.pinned(version.packVersionId()).filter(p -> !p.integrityFailed()).isPresent();
    List<TestRecords.Retest> again = readable ? retests(version, m) : List.of();
    return new RemediationDetail(
        view(m, version, catalogue.titles(version.packVersionId()), emails),
        readable
            ? catalogue.evidenceDefinitions(version.packVersionId()).stream()
                .filter(d -> d.requirementIds().contains(m.requirementId()))
                .map(d -> new ExpectedEvidence(d.definitionId(), d.title()))
                .toList()
            : List.of(),
        readable
            ? catalogue
                .requirement(version.packVersionId(), m.requirementId())
                .map(
                    r -> r.procedures().stream().map(PackCatalogue.Procedure::procedureId).toList())
                .orElse(List.of())
            : List.of(),
        readable && needsSystemEvidence(version, m.requirementId()),
        testsAgain(m, again),
        candidates(m, again),
        history);
  }

  /** The tests the requirement needs, and what was done of them since the measure opened. */
  private List<TestRecords.Retest> retests(VersionContext version, Measure m) {
    boolean needed =
        statuses.export(version.versionId(), version.versionNo()).stream()
            .filter(s -> m.requirementId().equals(s.get("requirementId")))
            .anyMatch(s -> !"not_required".equals(s.get("testing")));
    return !needed ? List.of() : tests.retests(version, m.requirementId(), m.openedAt(), null);
  }

  private static List<RetestView> testsAgain(Measure m, List<TestRecords.Retest> again) {
    return again.stream()
        .map(t ->
            new RetestView(
                t.testId(),
                t.objective(),
                !t.evidenceIds().isEmpty(),
                t.shownBy(Set.copyOf(m.proof())),
                t.permittedPlan()))
        .toList();
  }

  /** Whether a rule asks for more trust than an uploaded file ever has (T2). */
  private boolean needsSystemEvidence(VersionContext version, String requirementId) {
    return catalogue.rules(version.packVersionId(), requirementId, "evidence_sufficiency").stream()
        .map(r -> r.definition().path("sufficiency").path("minTrustLevel").asString(""))
        .anyMatch(level -> level.matches("T[3-9]_.*"));
  }

  /**
   * What was handed in for the requirement since the measure opened. Somebody who sees only their
   * own measures sees only their own files, and that the tests were done again: without naming
   * their results nobody could report the fix.
   */
  private List<ProofView> candidates(Measure m, List<TestRecords.Retest> again) {
    TenantContext me = TenantContextHolder.require();
    UUID onlyBy = me.hasAnyRole(SEE_ALL) ? null : me.userId().orElse(null);
    return evidence.accepted(m.versionId()).stream()
        .filter(i -> i.requirementId().equals(m.requirementId()))
        .filter(i -> i.receivedAt().isAfter(m.openedAt()))
        .filter(i ->
            onlyBy == null
                || onlyBy.equals(i.contributedBy())
                || again.stream().anyMatch(t -> t.evidenceIds().contains(i.evidenceId())))
        .map(i ->
            new ProofView(
                i.evidenceId(),
                i.fileName(),
                i.receivedAt().toInstant().toString(),
                i.read(),
                m.proof().contains(i.evidenceId())))
        .toList();
  }

  /**
   * Creates a measure for a gap. Returns its id, all the idempotency record keeps. {@code
   * suggestionId}: the suggestion of the AI it began with, or null.
   */
  Map<String, Object> create(String findingId, Plan plan, UUID suggestionId) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Matcher id = FINDING_ID.matcher(findingId);
    if (!id.matches()) {
      throw ApiException.notFound();
    }
    VersionContext version = visible(versions.byId(UUID.fromString(id.group(1))).orElse(null));
    String requirementId = id.group(2);
    if (!transitions.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    transitions.lock(version, requirementId);
    GapClass gap =
        statuses.export(version.versionId(), version.versionNo()).stream()
            .filter(s -> requirementId.equals(s.get("requirementId")))
            .findFirst()
            .flatMap(GapClass::of)
            .filter(GapClass::fixable)
            .orElseThrow(() ->
                ApiException.conflict(
                    "NOTHING_TO_FIX", "This requirement has no gap that a measure can fix"));
    requireText(plan);
    requireOwner(plan.ownerUserId(), version);
    requireDue(plan.dueDate());
    UUID remediationId = UUID.randomUUID();
    store.insert(
        remediationId,
        version.assessmentId(),
        version.versionId(),
        requirementId,
        null,
        gap.code(),
        plan,
        with(List.of(me), plan.ownerUserId()),
        me);
    if (suggestionId != null) {
      suggestions.takeOverMeasure(suggestionId, version.versionId(), requirementId, remediationId);
    }
    transitions.recordRemediation(
        version, requirementId, "open", "A measure was created", List.of(), me);
    Map<String, String> set =
        Map.of(
            "ownerUserId", plan.ownerUserId().toString(),
            "dueDate", plan.dueDate().toString(),
            "priority", plan.priority());
    store.event(
        remediationId,
        version.versionId(),
        "created",
        json.writeValueAsString(set),
        List.of(),
        null,
        me);
    Map<String, String> details = new HashMap<>(set);
    details.put("assessmentId", version.assessmentId().toString());
    details.put("requirementId", requirementId);
    details.put("gapClass", gap.code());
    if (suggestionId != null) {
      details.put("suggestionId", suggestionId.toString());
    }
    record("createRemediation", remediationId, details);
    announceOwner(remediationId, version, me);
    return Map.of("remediationId", remediationId.toString());
  }

  /**
   * Changes a measure; {@code ifMatch} is the etag of the state it was read in. A reported fix is
   * under review: it changes only when its status is set back, which withdraws the report.
   */
  RemediationView update(UUID id, String ifMatch, Changes c) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Measure seen = usable(id);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow(ApiException::notFound);
    Measure m = lock(seen, version, ifMatch);
    if ("closure_submitted".equals(m.status()) && c.status() == null) {
      throw ApiException.conflict(
          "CLOSURE_PENDING", "The fix waits for a decision; take the report back first");
    }
    Plan old = m.plan();
    Plan plan =
        new Plan(
            c.recommendation() == null ? old.recommendation() : c.recommendation(),
            c.securityImpact() == null ? old.securityImpact() : c.securityImpact(),
            c.priority() == null ? old.priority() : c.priority(),
            c.affectedComponents() == null ? old.affectedComponents() : c.affectedComponents(),
            c.ownerUserId() == null ? old.ownerUserId() : c.ownerUserId(),
            c.dueDate() == null ? old.dueDate() : c.dueDate(),
            c.retestRequired() == null ? old.retestRequired() : c.retestRequired());
    String status = c.status() == null ? m.status() : c.status();
    if (plan.equals(old) && status.equals(m.status())) {
      return get(id).remediation();
    }
    requireText(plan);
    Map<String, String> changed = new LinkedHashMap<>();
    if (!plan.ownerUserId().equals(old.ownerUserId())) {
      requireOwner(plan.ownerUserId(), version);
      changed.put("ownerUserId", plan.ownerUserId().toString());
    }
    if (!plan.dueDate().equals(old.dueDate())) {
      requireDue(plan.dueDate());
      changed.put("dueDate", plan.dueDate().toString());
    }
    if (!plan.priority().equals(old.priority())) {
      changed.put("priority", plan.priority());
    }
    if (!status.equals(m.status())) {
      changed.put("status", status);
    }
    if (plan.retestRequired() != old.retestRequired()) {
      changed.put("retestRequired", String.valueOf(plan.retestRequired()));
    }
    // The text itself stays out of the history and the audit trail.
    if (!plan.recommendation().equals(old.recommendation())) {
      changed.put("recommendation", "changed");
    }
    if (!plan.securityImpact().equals(old.securityImpact())) {
      changed.put("securityImpact", "changed");
    }
    if (!plan.affectedComponents().equals(old.affectedComponents())) {
      changed.put("affectedComponents", "changed");
    }
    store.update(id, plan, status, with(with(m.involved(), plan.ownerUserId()), me));
    if (!status.equals(m.status())) {
      transitions.recordRemediation(
          version, m.requirementId(), status, "The measure was changed", List.of(), me);
    }
    store.event(
        id, version.versionId(), "changed", json.writeValueAsString(changed), List.of(), null, me);
    record("updateRemediation", id, changed);
    if (changed.containsKey("ownerUserId")) {
      announceOwner(id, version, me);
    }
    return get(id).remediation();
  }

  /** Reports the fix as done, with proof; a person who was not involved decides (G11, G15). */
  Map<String, Object> report(UUID id, String ifMatch, List<UUID> evidenceIds, String comment) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Measure seen = usable(id);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow(ApiException::notFound);
    Measure m = lock(seen, version, ifMatch);
    if (!mayReport(m)) {
      throw ApiException.forbidden(
          "NOT_ELIGIBLE", "Only the responsible person or a manager reports a fix");
    }
    if ("closure_submitted".equals(m.status())) {
      throw ApiException.conflict("CLOSURE_PENDING", "The fix waits for a decision already");
    }
    if (comment != null) {
      requireText(comment);
    }
    List<UUID> proof = List.copyOf(new LinkedHashSet<>(evidenceIds));
    Map<UUID, EvidenceDirectory.Item> mapped =
        evidence.accepted(version.versionId()).stream()
            .filter(i -> i.requirementId().equals(m.requirementId()))
            .collect(Collectors.toMap(EvidenceDirectory.Item::evidenceId, i -> i, (a, b) -> a));
    if (!mapped.keySet().containsAll(proof)) {
      throw refused("PROOF_NOT_FOUND", "The proof is not accepted evidence of this requirement");
    }
    if (proof.stream().anyMatch(p -> !mapped.get(p).receivedAt().isAfter(m.openedAt()))) {
      throw refused("PROOF_TOO_OLD", "Proof has to be handed in after the measure was opened");
    }
    store.report(id, proof, with(m.involved(), me));
    UUID review =
        transitions
            .recordRemediation(
                version,
                m.requirementId(),
                "closed",
                comment == null ? "The fix was reported as done" : comment,
                proof,
                me)
            .orElseThrow();
    store.event(
        id,
        version.versionId(),
        "submitted",
        json.writeValueAsString(Map.of("reviewId", review.toString())),
        proof,
        comment,
        me);
    record(
        "submitRemediationClosure",
        id,
        Map.of(
            "assessmentId", version.assessmentId().toString(),
            "requirementId", m.requirementId(),
            "reviewId", review.toString(),
            "evidenceIds", String.join(",", proof.stream().map(UUID::toString).toList())));
    return Map.of("reviewId", review.toString());
  }

  @Override
  public Carried carryOver(VersionContext from, VersionContext to) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    int carried = 0;
    List<String> left =
        store.all(from.versionId()).stream()
            .filter(m -> !m.closed() && !transitions.tracks(to.versionId(), m.requirementId()))
            .map(Measure::requirementId)
            .sorted()
            .toList();
    // In requirement order, like every writer of several requirement rows.
    List<Measure> open =
        store.all(from.versionId()).stream()
            .filter(m -> !m.closed() && transitions.tracks(to.versionId(), m.requirementId()))
            .sorted(java.util.Comparator.comparing(Measure::requirementId))
            .toList();
    for (Measure m : open) {
      UUID id = UUID.randomUUID();
      transitions.lock(to, m.requirementId());
      store.insert(
          id,
          to.assessmentId(),
          to.versionId(),
          m.requirementId(),
          m.id(),
          m.gapClass(),
          m.plan(),
          with(with(m.involved(), m.createdBy()), me),
          me);
      transitions.recordRemediation(
          to,
          m.requirementId(),
          "open",
          "Taken over from version " + from.versionNo(),
          List.of(),
          me);
      store.event(id, to.versionId(), "carried_over", "{}", List.of(), null, me);
      record("carryOverRemediation", id, Map.of("from", m.id().toString()));
      carried++;
    }
    return new Carried(carried, left);
  }

  @Override
  public List<Reported> all(UUID versionId) {
    Set<UUID> withdrawn = store.withoutProof(versionId);
    return store.all(versionId).stream()
        .map(m ->
            new Reported(
                m.id(),
                m.requirementId(),
                m.gapClass(),
                m.plan().recommendation(),
                m.plan().securityImpact(),
                m.plan().priority(),
                m.plan().affectedComponents(),
                m.plan().ownerUserId(),
                m.plan().dueDate(),
                m.plan().retestRequired(),
                m.status(),
                withdrawn.contains(m.id()),
                m.proof(),
                m.openedAt(),
                m.closedAt(),
                m.rowVersion()))
        .toList();
  }

  // ---------- Helpers ----------

  /** The last id is whoever assigned the measure, so that they are not told about it. */
  private void announceOwner(UUID id, VersionContext version, UUID by) {
    outbox.append(
        "remediation.assigned",
        "remediation",
        id.toString(),
        List.of(version.assessmentId().toString(), version.versionId().toString(), by.toString()));
  }

  /** Locks version, requirement and measure in this order, and checks the etag. */
  private Measure lock(Measure seen, VersionContext version, String ifMatch) {
    transitions.lock(version, seen.requirementId());
    Measure m = store.lock(seen.id()).orElseThrow(ApiException::notFound);
    if (!etag(m).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED,
          "PRECONDITION_FAILED",
          "The measure changed since it was read");
    }
    if (m.closed()) {
      throw ApiException.conflict("REMEDIATION_CLOSED", "The measure is closed");
    }
    return m;
  }

  /** A measure the caller may see: in scope and, for most roles, their own. */
  private Measure usable(UUID id) {
    TenantContext me = TenantContextHolder.require();
    Measure m = store.find(id).orElseThrow(ApiException::notFound);
    visible(versions.byId(m.versionId()).orElse(null));
    if (!me.hasAnyRole(SEE_ALL) && !m.plan().ownerUserId().equals(me.userId().orElse(null))) {
      throw ApiException.notFound();
    }
    return m;
  }

  private static VersionContext visible(VersionContext version) {
    if (version == null
        || !TenantContextHolder.require().canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    return version;
  }

  private static boolean mayReport(Measure m) {
    TenantContext me = TenantContextHolder.require();
    return me.hasAnyRole(MAY_CHANGE) || m.plan().ownerUserId().equals(me.userId().orElse(null));
  }

  private void requireText(Plan plan) {
    requireText(plan.recommendation());
    requireText(plan.securityImpact());
    plan.affectedComponents().forEach(this::requireText);
    // Nothing spread over several entries either: a claim, or a number in pieces. Addresses are no
    // such pieces, although their digits together can look like a card number.
    refuse(guardrails.wording(String.join("\n", plan.affectedComponents())));
    requireText(
        plan.affectedComponents().stream()
            .filter(c -> c.matches("[0-9 -]+"))
            .collect(Collectors.joining(" ")));
  }

  private void requireText(String text) {
    refuse(guardrails.freeText(text));
  }

  private static void refuse(List<Map<String, String>> violations) {
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
  }

  private void requireOwner(UUID ownerUserId, VersionContext version) {
    members
        .activeMember(ownerUserId)
        .filter(m -> m.canAccessProduct(version.productId()))
        .filter(m -> m.roles().stream().anyMatch(MAY_OWN::contains))
        .orElseThrow(() ->
            refused("OWNER_NOT_ELIGIBLE", "This person may not upload evidence for this product"));
  }

  private static void requireDue(LocalDate due) {
    // It can still be yesterday where the person is.
    if (due.isBefore(LocalDate.now(ZoneOffset.UTC).minusDays(1))) {
      throw refused("DUE_DATE_PAST", "The due date is in the past");
    }
    if (due.isAfter(LocalDate.now(ZoneOffset.UTC).plusYears(5))) {
      throw refused("DUE_DATE_TOO_FAR", "The due date is more than five years away");
    }
  }

  private static List<UUID> with(List<UUID> people, UUID one) {
    Set<UUID> all = new LinkedHashSet<>(people);
    all.add(one);
    return List.copyOf(all);
  }

  private Map<UUID, String> owners(java.util.Collection<Measure> measures) {
    return members.emails(
        measures.stream().map(m -> m.plan().ownerUserId()).collect(Collectors.toSet()));
  }

  private static boolean overdue(Measure m) {
    return !m.closed() && m.plan().dueDate().isBefore(LocalDate.now(ZoneOffset.UTC));
  }

  static String findingId(UUID versionId, String requirementId) {
    return versionId + ":" + requirementId;
  }

  private static RemediationView view(
      Measure m, VersionContext version, Map<String, String> titles, Map<UUID, String> emails) {
    TenantContext me = TenantContextHolder.require();
    boolean open = !version.immutable() && !m.closed();
    return new RemediationView(
        m.id(),
        findingId(m.versionId(), m.requirementId()),
        m.assessmentId(),
        m.requirementId(),
        titles.get(m.requirementId()),
        m.gapClass(),
        m.plan().recommendation(),
        m.plan().securityImpact(),
        m.plan().priority(),
        m.plan().affectedComponents(),
        m.plan().ownerUserId(),
        emails.get(m.plan().ownerUserId()),
        Objects.equals(m.plan().ownerUserId(), me.userId().orElse(null)),
        m.plan().dueDate(),
        overdue(m),
        m.plan().retestRequired(),
        m.status(),
        m.carriedFrom() != null,
        version.immutable(),
        open && me.hasAnyRole(MAY_CHANGE),
        open && !"closure_submitted".equals(m.status()) && mayReport(m),
        m.openedAt().toInstant().toString(),
        m.closedAt() == null ? null : m.closedAt().toInstant().toString(),
        etag(m));
  }

  private static String etag(Measure m) {
    return "\"rm-" + m.rowVersion() + "\"";
  }

  private void record(String action, UUID id, Map<String, String> details) {
    audit.record(action, AuditOutcome.SUCCESS, "remediation", id.toString(), details);
  }

  private static ApiException refused(String code, String message) {
    return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
  }
}
