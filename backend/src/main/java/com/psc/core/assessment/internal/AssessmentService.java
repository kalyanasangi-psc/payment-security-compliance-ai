package com.psc.core.assessment.internal;

import com.psc.core.assessment.TestPreparation;
import com.psc.core.assessment.internal.AssessmentController.CompletionRequest;
import com.psc.core.assessment.internal.LifecyclePredicates.Evaluation;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.findings.Remediations;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.PackVersion;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.tenancy.ProductDirectory;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup;
import com.psc.pack.semver.Semver;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Assessments and versions (FR-ASM-01/02/06/07): creation with exact pins, guarded lifecycle
 * transitions, completion (G12, gate 20), scope decisions (G9), and new versions and pack migration
 * through human approval (FR-PACK-11, gate 19).
 */
@Service
class AssessmentService {

  /** API view ({@code AssessmentSummary}). */
  record Summary(
      UUID assessmentId,
      UUID environmentId,
      String name,
      int currentVersionNo,
      String lifecycleState,
      List<Map<String, Object>> packs,
      boolean immutable,
      String etag) {}

  private static final Pattern ETAG = Pattern.compile("^\"av-(\\d{1,9})-(\\d{1,18})\"$");

  /** From here on it is known which security tests are needed, and none may be forgotten. */
  private static final Set<String> WITH_TESTS =
      Set.of(
          "planning",
          "collection",
          "testing_authorization",
          "pending_test_results",
          "validation",
          "verification",
          "gap_analysis",
          "remediation",
          "reporting",
          "final_review");

  private static final Set<Role> CANCELLERS = Set.of(Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER);

  private final AssessmentStore store;
  private final PackCatalogue packs;
  private final ProductDirectory products;
  private final RequirementStatuses statuses;
  private final Guardrails guardrails;
  private final ReviewTasks reviews;
  private final LifecyclePredicates predicates;
  private final StepUp stepUp;
  private final Outbox outbox;
  private final AuditLog audit;
  private final JsonMapper json;
  private final VersionLookup versions;
  private final EvidenceDirectory evidence;
  private final Remediations remediations;
  private final RulePreviews rules;
  private final CustomerFacts customer;
  private final Quotas quotas;
  private final TestPreparation tests;
  private final EvidencePlans plans;

  AssessmentService(
      AssessmentStore store,
      PackCatalogue packs,
      ProductDirectory products,
      RequirementStatuses statuses,
      Guardrails guardrails,
      ReviewTasks reviews,
      LifecyclePredicates predicates,
      StepUp stepUp,
      Outbox outbox,
      AuditLog audit,
      JsonMapper json,
      VersionLookup versions,
      EvidenceDirectory evidence,
      Remediations remediations,
      RulePreviews rules,
      CustomerFacts customer,
      Quotas quotas,
      TestPreparation tests,
      EvidencePlans plans) {
    this.store = store;
    this.packs = packs;
    this.products = products;
    this.statuses = statuses;
    this.guardrails = guardrails;
    this.reviews = reviews;
    this.predicates = predicates;
    this.stepUp = stepUp;
    this.outbox = outbox;
    this.audit = audit;
    this.json = json;
    this.versions = versions;
    this.evidence = evidence;
    this.remediations = remediations;
    this.rules = rules;
    this.customer = customer;
    this.quotas = quotas;
    this.tests = tests;
    this.plans = plans;
  }

  // ---------- Reads ----------

  /** The current version of an assessment visible to the caller, or 404. */
  @Transactional(propagation = Propagation.MANDATORY)
  VersionRow visible(UUID assessmentId) {
    VersionRow row = store.current(assessmentId).orElseThrow(ApiException::notFound);
    requireProduct(row);
    return row;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Summary summary(VersionRow row) {
    // Identity only, so an assessment whose pack fails verification can still be listed, read and
    // cancelled; every use of the content still refuses it (ADR-0033 amd. 3).
    PackCatalogue.Pinned identity = packs.pinned(row.packVersionId()).orElseThrow();
    PackVersion pack = identity.version();
    Map<String, Object> pinned = new LinkedHashMap<>();
    pinned.put("packId", pack.packId());
    pinned.put("packVersion", pack.packVersion());
    pinned.put("advisory", pack.defective());
    pinned.put("integrityFailed", identity.integrityFailed());
    return new Summary(
        row.assessmentId(),
        row.environmentId(),
        row.name(),
        row.currentVersionNo(),
        row.lifecycleState(),
        List.of(pinned),
        row.immutable(),
        etag(row));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  List<VersionRow> list(UUID after, int limit) {
    TenantContext context = TenantContextHolder.require();
    return store.list(
        context.tenantWide(),
        List.copyOf(context.productScope()),
        List.copyOf(context.assessmentScope()),
        after,
        limit);
  }

  /**
   * The visible assessments of one organization. An organization of another tenant, or one without
   * a product in the caller's scope, is reported as 404, as in {@code listProducts}.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  List<VersionRow> listOfOrganization(UUID organizationId, UUID after, int limit) {
    TenantContext context = TenantContextHolder.require();
    Set<UUID> all =
        products.productsOfOrganization(organizationId).orElseThrow(ApiException::notFound);
    if (context.limitedToAssessments()) {
      List<UUID> own = store.ofProducts(all, List.copyOf(context.assessmentScope()));
      if (own.isEmpty()) {
        throw ApiException.notFound();
      }
      return store.list(false, List.of(), own, after, limit);
    }
    List<UUID> visible = all.stream().filter(context::canAccessProduct).toList();
    if (visible.isEmpty() && !context.tenantWide()) {
      throw ApiException.notFound();
    }
    return store.list(false, visible, List.of(), after, limit);
  }

  /** The export view of one version ({@code assessment.schema.json}). */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> exportVersion(UUID assessmentId, int versionNo) {
    visible(assessmentId);
    VersionRow row = store.byVersionNo(assessmentId, versionNo).orElseThrow(ApiException::notFound);
    PackVersion pack = packs.version(row.packVersionId()).orElseThrow();
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("schemaVersion", "1.0");
    view.put("assessmentId", row.assessmentId().toString());
    view.put("versionNo", row.versionNo());
    if (row.supersedesVersionNo() != null) {
      view.put("supersedesVersionNo", row.supersedesVersionNo());
    }
    view.put("environmentId", row.environmentId().toString());
    view.put("architectureVersionId", null);
    view.put(
        "packs",
        List.of(
            Map.of(
                "packId", pack.packId(),
                "packVersion", pack.packVersion(),
                "advisory", pack.defective())));
    view.put("pins", json.readTree(row.pinsJson()));
    view.put("lifecycleState", row.lifecycleState());
    view.put("requirements", statuses.export(row.versionId(), row.versionNo()));
    return view;
  }

  /** Deterministic counters ({@code Coverage}); evidence and test counters arrive in 1.5. */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> coverage(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    Counts c = statuses.counts(row.versionId());
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("totalRequirements", c.total());
    view.put("applicable", c.applicable());
    view.put("notApplicable", c.notApplicable());
    view.put("conditionallyApplicable", c.conditionallyApplicable());
    // A pending not-applicable decision is not yet a conclusion: counted as undetermined.
    view.put("undetermined", c.undetermined() + c.pendingNotApplicable());
    view.put("unassessed", c.unassessed());
    view.put("requiredAssessorApprovals", reviews.live(row.versionId()).size());
    view.put("outstandingGaps", c.outstandingGaps());
    view.put("label", "internal_readiness_not_official_score");
    return view;
  }

  /** A state that may follow, with what still blocks it; {@code completion} needs step-up. */
  record NextStep(String to, boolean completion, List<Map<String, String>> blocking) {

    NextStep {
      blocking = List.copyOf(blocking);
    }
  }

  /** Where the version stands and what may follow ({@code AssessmentProgress}). */
  record Progress(
      String state,
      boolean cancellable,
      List<NextStep> nextSteps,
      RequirementStatuses.Results results,
      List<Unread> unreadEvidence) {

    Progress {
      nextSteps = List.copyOf(nextSteps);
      unreadEvidence = List.copyOf(unreadEvidence);
    }
  }

  /** Files of a requirement that nobody has recorded an answer about. */
  record Unread(String requirementId, int files) {}

  /**
   * The possible next steps with the same predicates and guard G12 that the transition itself
   * evaluates. A preview: the transition evaluates them again under its lock.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Progress progress(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    String state = row.lifecycleState();
    boolean cancellable = !row.immutable() && !Lifecycle.FINAL.contains(state);
    if (row.immutable() && !Lifecycle.APPROVED.equals(state)) {
      return new Progress(state, false, List.of(), statuses.results(row.versionId()), List.of());
    }
    PackCatalogue.Pinned pack = packs.pinned(row.packVersionId()).orElseThrow();
    List<Map<String, String>> unusable =
        pack.integrityFailed()
            ? List.of(
                Map.of(
                    "code",
                    "PACK_INTEGRITY_FAILED",
                    "message",
                    "The pack version failed its integrity check and is not used"))
            : List.of();
    List<NextStep> steps = new ArrayList<>();
    if ("final_review".equals(state)) {
      steps.add(
          new NextStep(
              Lifecycle.APPROVED,
              true,
              unusable.isEmpty() ? completionBlockers(row, pack.version()) : unusable));
    }
    for (String to : Lifecycle.next(state)) {
      steps.add(
          new NextStep(
              to, false, unusable.isEmpty() ? blocking(predicates.evaluate(row, to)) : unusable));
    }
    return new Progress(
        state,
        cancellable,
        steps,
        statuses.results(row.versionId()),
        row.immutable() || pack.integrityFailed() ? List.of() : unread(row));
  }

  /**
   * Accepted evidence that nobody has read, for requirements that apply and whose evidence the pack
   * asks something about. It may change a result, so completing without it is a decision.
   */
  private List<Unread> unread(VersionRow row) {
    Set<String> asked =
        packs.evidenceDefinitions(row.packVersionId()).stream()
            .filter(d -> !d.questions().isEmpty())
            .flatMap(d -> d.requirementIds().stream())
            .collect(Collectors.toSet());
    Map<String, Integer> files = new LinkedHashMap<>();
    for (EvidenceDirectory.Item item : evidence.accepted(row.versionId())) {
      if (!item.read() && asked.contains(item.requirementId())) {
        files.merge(item.requirementId(), 1, Integer::sum);
      }
    }
    return statuses.export(row.versionId(), row.versionNo()).stream()
        .filter(s -> !"not_applicable".equals(s.get("applicability")))
        .map(s -> String.valueOf(s.get("requirementId")))
        .filter(files::containsKey)
        .map(id -> new Unread(id, files.get(id)))
        .toList();
  }

  private List<Map<String, String>> completionBlockers(VersionRow row, PackVersion pack) {
    List<Map<String, String>> blockers =
        new ArrayList<>(
            guardrails.completionBlockers(
                row.versionId(), reviews.live(row.versionId()).size(), pack.defective()));
    blockers.addAll(
        blocking(
            List.of(
                predicates.exclusionsHold(row),
                predicates.notApplicableHolds(row),
                predicates.planComplete(row))));
    return blockers;
  }

  private static List<Map<String, String>> blocking(List<Evaluation> evaluations) {
    return evaluations.stream()
        .filter(Evaluation::blocks)
        .map(e -> Map.of("code", e.code(), "message", e.message()))
        .toList();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  List<Map<String, Object>> scopeDecisions(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    Map<String, String> labels = packs.scopeCategoryLabels(row.packVersionId());
    return store.liveScopeDecisions(row.versionId()).stream()
        .map(s -> scopeView(s, labels))
        .toList();
  }

  /** What a person chooses from: the categories of the pinned pack version. */
  @Transactional(propagation = Propagation.MANDATORY)
  List<Map<String, Object>> scopeCategories(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    return ScopeCategoryChoice.usable(packs.scopeCategories(row.packVersionId())).stream()
        .map(c ->
            Map.<String, Object>of(
                "categoryId", c.categoryId(), "label", c.label(), "decision", c.decision()))
        .toList();
  }

  // ---------- Creation ----------

  @Transactional(propagation = Propagation.MANDATORY)
  Summary create(UUID environmentId, List<String> packIds, String name) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    if (packIds.size() != 1) {
      throw ApiException.badRequest(
          "ONE_PACK_PER_ASSESSMENT", "Phase 1 assessments use exactly one pack (FR-ASM-01)");
    }
    UUID productId =
        products.productOfEnvironment(environmentId).orElseThrow(ApiException::notFound);
    if (!context.canAccessProduct(productId)) {
      throw ApiException.notFound();
    }
    requireText(name);
    String packId = packIds.get(0);
    requireEntitled(packId);
    PackVersion pack =
        packs
            .published(packId)
            .filter(p -> !p.defective())
            .orElseThrow(() ->
                ApiException.conflict(
                    "NO_PUBLISHED_PACK_VERSION", "The pack has no usable published version"));
    String runtime = runtime(pack);
    quotas.require(Quota.ASSESSMENTS, 1);
    UUID assessmentId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    store.insertAssessment(assessmentId, productId, environmentId, name, me);
    store.insertVersion(
        versionId, assessmentId, 1, null, runtime, pins(runtime), null, me, pack.versionId());
    int enumerated = statuses.enumerate(versionId);
    outbox.append(
        "assessment.created", "assessment", assessmentId.toString(), List.of(versionId.toString()));
    audit.record(
        "createAssessment",
        AuditOutcome.SUCCESS,
        "assessment",
        assessmentId.toString(),
        Map.of(
            "packId", pack.packId(),
            "packVersion", pack.packVersion(),
            "rulesRuntime", runtime,
            "requirements", Integer.toString(enumerated)));
    return summary(store.current(assessmentId).orElseThrow());
  }

  // ---------- Lifecycle ----------

  @Transactional(propagation = Propagation.MANDATORY)
  Summary transition(UUID assessmentId, String to, String rationale, String ifMatch) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    visible(assessmentId);
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    requireEtag(row, ifMatch);
    requireText(rationale);
    String from = row.lifecycleState();
    if (!Lifecycle.known(to)) {
      throw ApiException.badRequest("INVALID_REQUEST", "Unknown lifecycle state");
    }
    if (Lifecycle.APPROVED.equals(to)) {
      throw ApiException.conflict(
          "USE_COMPLETION", "approved_readiness is reached only through completion");
    }
    if (row.immutable() && !(Lifecycle.APPROVED.equals(from) && Lifecycle.MONITORING.equals(to))) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    List<Evaluation> evaluations;
    String closed = null;
    if (Lifecycle.CANCELLED.equals(to)) {
      if (Lifecycle.FINAL.contains(from)) {
        throw edgeRefused(from, to);
      }
      if (!context.tenantWide() || !context.hasAnyRole(CANCELLERS)) {
        throw ApiException.forbidden(
            "NOT_ELIGIBLE", "Cancellation needs a tenant-wide administrator or compliance manager");
      }
      evaluations = List.of(Evaluation.met("cancellation"));
      closed = "cancelled";
    } else {
      // The pinned pack version must still verify, before anything is written (ADR-0033 amd. 2).
      // Cancellation uses no pack content, so an assessment whose pack fails verification can
      // still be cancelled (ADR-0033 amd. 3).
      packs.version(row.packVersionId());
      if (!Lifecycle.edge(from, to)) {
        throw edgeRefused(from, to);
      }
      plans.prepare(row.versionId());
      if (WITH_TESTS.contains(from)) {
        tests.refresh(row.versionId());
      }
      evaluations = predicates.evaluate(row, to);
    }
    List<Map<String, String>> blocking = blocking(evaluations);
    if (!blocking.isEmpty()) {
      audit.recordIndependently(
          "transitionAssessmentLifecycle",
          AuditOutcome.DENIED,
          "assessment_version",
          row.versionId().toString(),
          Map.of(
              "from",
              from,
              "to",
              to,
              "reasons",
              String.join(",", blocking.stream().map(b -> b.get("code")).toList())));
      throw ApiException.rejected("Lifecycle exit conditions are not met", blocking);
    }
    if (closed != null) {
      tests.close(row.versionId());
      reviews.cancelLive(row.versionId());
    }
    if (!store.updateLifecycle(row.versionId(), row.rowVersion(), to, closed)) {
      throw preconditionFailed();
    }
    store.insertLifecycleHistory(
        row.versionId(),
        from,
        to,
        me,
        rationale,
        json.writeValueAsString(evaluations.stream().map(Evaluation::asMap).toList()));
    if ("planning".equals(to)) {
      plans.reconcile(row.versionId());
      tests.refresh(row.versionId());
    }
    if ("profile_confirmation".equals(to)) {
      reviews.raise(
          new ReviewTasks.NewTask(
              row.assessmentId(),
              row.versionId(),
              row.productId(),
              ReviewKind.PROFILE_CONFIRMATION,
              "assessment_version",
              row.versionId().toString(),
              me,
              Map.of()));
    }
    outbox.append(
        "assessment.lifecycle_changed",
        "assessment_version",
        row.versionId().toString(),
        List.of(row.assessmentId().toString()));
    audit.record(
        "transitionAssessmentLifecycle",
        AuditOutcome.SUCCESS,
        "assessment_version",
        row.versionId().toString(),
        Map.of("from", from, "to", to));
    return summary(store.current(assessmentId).orElseThrow());
  }

  /**
   * Completion (FR-ASM-07): G12, then the version becomes immutable (gate 20). {@code seen} is the
   * fingerprint of the results the person looked at, or null for a client that does not say. {@code
   * despiteUnread}: the person confirmed that evidence nobody has read does not matter.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Summary complete(UUID assessmentId, CompletionRequest request, String ifMatch, String assertion) {
    String seen = request.resultsFingerprint();
    boolean despiteUnread = Boolean.TRUE.equals(request.despiteUnreadEvidence());
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    visible(assessmentId);
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    requireEtag(row, ifMatch);
    if (row.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    Map<String, String> details =
        new HashMap<>(
            stepUp.verify(
                "requestCompletion",
                "assessment",
                assessmentId.toString(),
                bound(ifMatch, request),
                assertion));
    if (!"final_review".equals(row.lifecycleState())) {
      throw ApiException.conflict(
          "LIFECYCLE_NOT_FINAL_REVIEW", "Completion is requested from final_review");
    }
    // The version row is locked, so no requirement changes from here on.
    String fingerprint = statuses.results(row.versionId()).fingerprint();
    if (seen != null && !seen.equals(fingerprint)) {
      throw ApiException.conflict(
          "RESULTS_CHANGED", "The results have changed since they were shown");
    }
    details.put("resultsFingerprint", fingerprint);
    PackVersion pack = packs.version(row.packVersionId()).orElseThrow();
    plans.prepare(row.versionId());
    List<Map<String, String>> blockers = completionBlockers(row, pack);
    if (!blockers.isEmpty()) {
      audit.recordIndependently(
          "requestCompletion",
          AuditOutcome.DENIED,
          "assessment_version",
          row.versionId().toString(),
          Map.of("reasons", String.join(",", blockers.stream().map(b -> b.get("code")).toList())));
      throw ApiException.rejected("Completion is blocked", blockers);
    }
    // Applicability or answers may have changed since the tests were last looked at.
    tests.refresh(row.versionId());
    if (!statuses.results(row.versionId()).fingerprint().equals(fingerprint)) {
      throw ApiException.conflict(
          "TESTS_CHANGED",
          "Which security tests are needed has changed. Go back to collecting evidence");
    }
    int unread = unread(row).stream().mapToInt(Unread::files).sum();
    if (unread > 0 && !despiteUnread) {
      throw ApiException.conflict(
          "UNREAD_EVIDENCE", "Nobody has read " + unread + " accepted file(s) yet");
    }
    details.put("unreadEvidence", Integer.toString(unread));
    tests.close(row.versionId());
    if (!store.updateLifecycle(
        row.versionId(), row.rowVersion(), Lifecycle.APPROVED, "completed")) {
      throw preconditionFailed();
    }
    store.insertLifecycleHistory(
        row.versionId(),
        row.lifecycleState(),
        Lifecycle.APPROVED,
        me,
        null,
        "[{\"predicate\":\"G12\",\"result\":\"met\"}]");
    outbox.append(
        "assessment.lifecycle_changed",
        "assessment_version",
        row.versionId().toString(),
        List.of(row.assessmentId().toString()));
    details.put("from", row.lifecycleState());
    details.put("to", Lifecycle.APPROVED);
    audit.record(
        "requestCompletion",
        AuditOutcome.SUCCESS,
        "assessment_version",
        row.versionId().toString(),
        details);
    return summary(store.current(assessmentId).orElseThrow());
  }

  // ---------- Scope decisions ----------

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> proposeScope(
      UUID assessmentId,
      String componentRef,
      String category,
      String decision,
      String justification) {
    return proposeScope(assessmentId, componentRef, category, decision, justification, null, "[]");
  }

  /**
   * Proposes a scope decision; {@code agentRunId} is set for AI proposals (source {@code ai},
   * proposer = the run's initiating principal, who then may not approve the exclusion). An AI
   * proposal never supersedes a human decision or an accepted one, and so never cancels a review a
   * person raised (security review 1.6a H1); {@code citationsJson} keeps its lineage (L5). The only
   * place that writes scope decisions: whatever proposes one is checked here. {@code chosen} is the
   * person's category; for the AI the pinned pack decides (ADR-0033 amendment 6).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> proposeScope(
      UUID assessmentId,
      String named,
      String chosen,
      String decision,
      String justification,
      UUID agentRunId,
      String citationsJson) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    VersionRow visibleRow = visible(assessmentId);
    // Share lock: serialised with lifecycle transitions and completion (review L6).
    store.lockVersionShared(visibleRow.versionId());
    VersionRow row = store.current(assessmentId).orElseThrow(ApiException::notFound);
    if (row.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // The pinned pack version must still verify (ADR-0033 amendment 2).
    packs.version(row.packVersionId());
    if (!Set.of("scoping", "scope_review").contains(row.lifecycleState())) {
      throw ApiException.conflict(
          "LIFECYCLE_STATE", "Scope decisions are proposed during scoping or scope review");
    }
    // The name goes into the audit trail, so it is checked before anything is recorded.
    requireText(named);
    String componentRef = knownName(row.versionId(), named);
    List<Map<String, String>> violations = guardrails.scopeDecision(decision, justification);
    if (!violations.isEmpty()) {
      audit.recordIndependently(
          "proposeScopeDecision",
          AuditOutcome.DENIED,
          "assessment_version",
          row.versionId().toString(),
          Map.of(
              "componentRef",
              componentRef,
              "reasons",
              String.join(",", violations.stream().map(v -> v.get("code")).toList())));
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
    if (agentRunId != null) {
      Optional<String[]> live = store.lockLiveScopeDecision(row.versionId(), componentRef);
      if (live.isPresent()
          && (!"ai".equals(live.get()[0])
              || Set.of("accepted", "rejected").contains(live.get()[1]))) {
        audit.recordIndependently(
            "proposeScopeDecision",
            AuditOutcome.DENIED,
            "assessment_version",
            row.versionId().toString(),
            Map.of(
                "componentRef",
                componentRef,
                "reason",
                "scope_decision_human_owned",
                "agentRunId",
                agentRunId.toString()));
        throw ApiException.conflict(
            "SCOPE_DECISION_HUMAN_OWNED",
            "A person's or an accepted decision for this component is not replaced by the AI");
      }
      requireScopeRuleResult(row, componentRef, decision);
    }
    String category = scopeCategory(row, componentRef, chosen, decision, agentRunId != null);
    store
        .supersedeScopeDecision(row.versionId(), componentRef)
        .ifPresent(
            prior -> reviews.cancel(row.versionId(), ReviewKind.SCOPE_APPROVAL, prior.toString()));
    UUID id = UUID.randomUUID();
    boolean exclusion = "out".equals(decision);
    store.insertScopeDecision(
        id,
        row.versionId(),
        componentRef,
        category,
        decision,
        justification,
        exclusion ? "pending" : "not_required",
        me,
        agentRunId,
        citationsJson);
    if (exclusion) {
      UUID review =
          reviews.raise(
              new ReviewTasks.NewTask(
                  row.assessmentId(),
                  row.versionId(),
                  row.productId(),
                  ReviewKind.SCOPE_APPROVAL,
                  "scope_decision",
                  id.toString(),
                  me,
                  Map.of("componentRef", componentRef)));
      store.linkScopeReview(id, review);
    }
    outbox.append(
        "scope_decision.proposed",
        "scope_decision",
        id.toString(),
        List.of(row.assessmentId().toString()));
    audit.record(
        "proposeScopeDecision",
        AuditOutcome.SUCCESS,
        "scope_decision",
        id.toString(),
        scopeDetails(componentRef, decision, category, agentRunId));
    return scopeView(
        store.liveScopeDecisions(row.versionId()).stream()
            .filter(s -> s.id().equals(id))
            .findFirst()
            .orElseThrow(),
        packs.scopeCategoryLabels(row.packVersionId()));
  }

  /** The category from the pinned pack, or a refusal before anything is written. */
  private String scopeCategory(
      VersionRow row, String component, String chosen, String decision, boolean ai) {
    List<PackCatalogue.ScopeCategory> declared = packs.scopeCategories(row.packVersionId());
    ScopeCategoryChoice choice =
        ai
            ? ScopeCategoryChoice.ofAi(declared, decision)
            : ScopeCategoryChoice.ofPerson(declared, chosen, decision);
    if (choice.refusal() == null) {
      if (choice.category() != null) {
        // It is stored and audited, so it is checked like every other text, though a pack names it.
        requireText(choice.category());
      }
      return choice.category();
    }
    audit.recordIndependently(
        "proposeScopeDecision",
        AuditOutcome.DENIED,
        "assessment_version",
        row.versionId().toString(),
        Map.of("componentRef", component, "reasons", choice.refusal()));
    throw ApiException.rejected(
        "Rejected by compliance guardrails",
        List.of(Map.of("code", choice.refusal(), "message", choice.message())));
  }

  /** For the audit trail; what a decision does not have is left out. */
  private static Map<String, String> scopeDetails(
      String component, String decision, String category, UUID agentRunId) {
    Map<String, String> details = new LinkedHashMap<>();
    details.put("componentRef", component);
    details.put("decision", decision);
    if (category != null) {
      details.put("category", category);
    }
    if (agentRunId != null) {
      details.put("source", "ai");
      details.put("agentRunId", agentRunId.toString());
    }
    return details;
  }

  /** The AI explains what the pack's scope rules say of confirmed facts; it never chooses. */
  private void requireScopeRuleResult(VersionRow row, String component, String decision) {
    if (!("in".equals(decision) ? "in_scope" : "investigate")
        .equals(scopeResult(row.versionId(), component))) {
      audit.recordIndependently(
          "proposeScopeDecision",
          AuditOutcome.DENIED,
          "assessment_version",
          row.versionId().toString(),
          Map.of("componentRef", component, "reasons", "AI_RESULT_NOT_FROM_RULES"));
      throw ApiException.rejected(
          "Rejected by compliance guardrails",
          List.of(
              Map.of(
                  "code",
                  "AI_RESULT_NOT_FROM_RULES",
                  "message",
                  "The decision does not follow from the pack's rules and the confirmed facts")));
    }
  }

  private String scopeResult(UUID versionId, String component) {
    return rules
        .scopeOf(versions.byId(versionId).orElseThrow(ApiException::notFound), List.of(component))
        .get(component);
  }

  /** The component as it is already known here, whatever the capitals, so that it is one thing. */
  private String knownName(UUID versionId, String component) {
    return java.util.stream.Stream.concat(
            store.liveScopeDecisions(versionId).stream().map(ScopeRow::componentRef),
            customer.components(versionId).keySet().stream())
        .filter(component::equalsIgnoreCase)
        .findFirst()
        .orElse(component);
  }

  /** Components with a scope decision in force, whatever their capitals. */
  @Transactional(propagation = Propagation.MANDATORY)
  Set<String> decidedComponents(UUID versionId) {
    Set<String> decided = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    store.liveScopeDecisions(versionId).forEach(s -> decided.add(s.componentRef()));
    return decided;
  }

  /** Who recorded facts that scope rules can use for the component of a scope task (G15). */
  @Transactional(propagation = Propagation.MANDATORY)
  Set<UUID> scopeDeclarants(ReviewTasks.Task task) {
    return store
        .scopeDecision(UUID.fromString(task.subjectRef()))
        .map(s -> {
          Set<UUID> people =
              new java.util.HashSet<>(
                  customer.componentDeclarants(task.versionId(), s.componentRef()));
          people.addAll(customer.environmentDeclarants(task.versionId()));
          return people;
        })
        .orElse(Set.of());
  }

  /** What a reviewer of one of this module's tasks decides. */
  @Transactional(propagation = Propagation.MANDATORY)
  ReviewOutcomes.Subject describe(ReviewTasks.Task task) {
    VersionRow row = store.byVersionId(task.versionId()).orElseThrow(ApiException::notFound);
    PackVersion pack = packs.pinned(row.packVersionId()).orElseThrow().version();
    List<ReviewOutcomes.Detail> details = new ArrayList<>();
    if (task.kind() == ReviewKind.SCOPE_APPROVAL) {
      ScopeRow scope =
          store
              .scopeDecision(UUID.fromString(task.subjectRef()))
              .orElseThrow(ApiException::notFound);
      if (scope.category() != null) {
        details.add(
            new ReviewOutcomes.Detail(
                "category",
                ScopeCategoryLabels.of(scope, packs.scopeCategoryLabels(row.packVersionId()))));
      }
      details.add(new ReviewOutcomes.Detail("decision", scope.decision()));
      details.add(new ReviewOutcomes.Detail("source", scope.source()));
      details.add(new ReviewOutcomes.Detail("reason", scope.justification()));
      if (!row.immutable()) {
        factsState(row, scope)
            .ifPresent(s -> details.add(new ReviewOutcomes.Detail("facts_state", s)));
      }
      return new ReviewOutcomes.Subject(scope.componentRef(), details);
    }
    products
        .names(row.environmentId())
        .ifPresent(n -> {
          details.add(new ReviewOutcomes.Detail("product", n.product()));
          details.add(new ReviewOutcomes.Detail("environment", n.environment()));
          details.add(new ReviewOutcomes.Detail("environment_kind", n.kind()));
        });
    details.add(new ReviewOutcomes.Detail("pack", pack.packId() + " " + pack.packVersion()));
    if (task.kind() == ReviewKind.MIGRATION_APPROVAL) {
      packs
          .pinned(UUID.fromString(task.payload().path("targetPackVersionId").asString()))
          .map(PackCatalogue.Pinned::version)
          .ifPresent(t ->
              details.add(
                  new ReviewOutcomes.Detail("new_pack", t.packId() + " " + t.packVersion())));
      String reason = task.payload().path("reason").asString("");
      if (!reason.isEmpty()) {
        details.add(new ReviewOutcomes.Detail("reason", reason));
      }
    }
    return new ReviewOutcomes.Subject(row.name(), details);
  }

  /**
   * What the confirmed facts say of the proposal; of a person's only when they speak against it.
   */
  private Optional<String> factsState(VersionRow row, ScopeRow scope) {
    if (packs.pinned(row.packVersionId()).orElseThrow().integrityFailed()) {
      return Optional.of("cannot_be_checked");
    }
    String result = scopeResult(row.versionId(), scope.componentRef());
    if ("ai".equals(scope.source())) {
      return Optional.of("investigate".equals(result) ? "support_it" : "no_longer_support_it");
    }
    return "in_scope".equals(result) ? Optional.of("speak_against_it") : Optional.empty();
  }

  /** Applies a scope_approval decision. */
  @Transactional(propagation = Propagation.MANDATORY)
  void decideScope(ReviewTasks.Task task, boolean approve) {
    if (store.lockVersionShared(task.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    ScopeRow scope =
        store
            .lockScopeDecision(UUID.fromString(task.subjectRef()))
            .orElseThrow(ApiException::notFound);
    if (!"pending".equals(scope.approvalState())) {
      throw ApiException.conflict("SCOPE_DECISION_DECIDED", "The scope decision is not pending");
    }
    if (approve
        && "ai".equals(scope.source())
        && !"investigate".equals(scopeResult(task.versionId(), scope.componentRef()))) {
      throw ApiException.conflict(
          "REVIEW_SUBJECT_CHANGED",
          "The facts behind this proposal changed: the pack's rules no longer lead to it");
    }
    store.setScopeApproval(scope.id(), approve ? "accepted" : "rejected");
  }

  // ---------- New versions and migration ----------

  @Transactional(propagation = Propagation.MANDATORY)
  UUID requestVersion(UUID assessmentId, String reason, Optional<String[]> migrateTo) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    visible(assessmentId);
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    requireText(reason);
    quotas.requireActivePlan();
    PackVersion pinned = packs.version(row.packVersionId()).orElseThrow();
    requireEntitled(pinned.packId());
    PackVersion target = pinned;
    if (migrateTo.isPresent()) {
      String[] wanted = migrateTo.get();
      if (!wanted[0].equals(pinned.packId())) {
        throw ApiException.badRequest(
            "MIGRATION_PACK_MISMATCH", "Migration must target the pinned pack (FR-ASM-01)");
      }
      target =
          packs
              .version(wanted[0], wanted[1])
              .orElseThrow(() ->
                  ApiException.badRequest(
                      "UNKNOWN_PACK_VERSION", "The pack version is not installed"));
      if (Semver.parse(target.packVersion()).compareTo(Semver.parse(pinned.packVersion())) <= 0) {
        throw ApiException.badRequest(
            "MIGRATION_NOT_NEWER", "Migration targets a newer pack version");
      }
    }
    if (!"published".equals(target.state()) || target.defective()) {
      throw ApiException.conflict(
          "PACK_VERSION_NOT_USABLE",
          "The target pack version is not published or is under advisory");
    }
    if (reviews.live(row.versionId()).stream()
        .anyMatch(t -> t.kind() == ReviewKind.MIGRATION_APPROVAL)) {
      throw ApiException.conflict("VERSION_REQUEST_PENDING", "A new-version request is pending");
    }
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("targetPackVersionId", target.versionId().toString());
    payload.put("fromVersionNo", row.versionNo());
    payload.put("reason", reason);
    UUID review =
        reviews.raise(
            new ReviewTasks.NewTask(
                row.assessmentId(),
                row.versionId(),
                row.productId(),
                ReviewKind.MIGRATION_APPROVAL,
                "assessment_version",
                row.versionId().toString(),
                me,
                payload));
    audit.record(
        "requestNewAssessmentVersion",
        AuditOutcome.SUCCESS,
        "assessment",
        row.assessmentId().toString(),
        Map.of(
            "reviewId", review.toString(),
            "fromPackVersion", pinned.packVersion(),
            "toPackVersion", target.packVersion()));
    return review;
  }

  /**
   * Applies an approved migration_approval: closes the subject version (superseded) and creates the
   * next version pinned to the target pack version with freshly enumerated statuses. The prior
   * version and its history stay unchanged (gate 19).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  void createApprovedVersion(ReviewTasks.Task task, UUID decidedBy) {
    VersionRow row = store.lockCurrent(task.assessmentId()).orElseThrow(ApiException::notFound);
    if (!row.versionId().equals(task.versionId())) {
      throw ApiException.conflict("VERSION_REQUEST_STALE", "A newer version already exists");
    }
    JsonNode payload = task.payload();
    PackVersion target =
        packs
            .version(UUID.fromString(payload.path("targetPackVersionId").asString()))
            .filter(p -> "published".equals(p.state()) && !p.defective())
            .orElseThrow(() ->
                ApiException.conflict(
                    "PACK_VERSION_NOT_USABLE", "The target pack version is no longer usable"));
    requireEntitled(target.packId());
    String runtime = runtime(target);
    quotas.requireActivePlan();
    if (row.immutable()) {
      quotas.require(Quota.ASSESSMENTS, 1); // a closed assessment is open again
    }
    tests.close(row.versionId());
    reviews.cancelLive(row.versionId());
    store.supersede(row.versionId());
    UUID versionId = UUID.randomUUID();
    int next = row.versionNo() + 1;
    store.insertVersion(
        versionId,
        row.assessmentId(),
        next,
        row.versionNo(),
        runtime,
        pins(runtime),
        "Approved new version (review " + task.reviewId() + ")",
        decidedBy,
        target.versionId());
    store.setCurrentVersion(row.assessmentId(), next);
    statuses.enumerate(versionId);
    Remediations.Carried carried =
        remediations.carryOver(
            versions.byId(row.versionId()).orElseThrow(), versions.byId(versionId).orElseThrow());
    outbox.append(
        "assessment.version_created",
        "assessment_version",
        versionId.toString(),
        List.of(row.assessmentId().toString(), row.versionId().toString()));
    audit.record(
        "createAssessmentVersion",
        AuditOutcome.SUCCESS,
        "assessment_version",
        versionId.toString(),
        Map.of(
            "versionNo", Integer.toString(next),
            "supersedes", Integer.toString(row.versionNo()),
            "packVersion", target.packVersion(),
            "remediations", Integer.toString(carried.measures()),
            "remediationsLeft", String.join(",", carried.left()),
            "reviewId", task.reviewId().toString()));
  }

  // ---------- Helpers ----------

  /** Step-up covers the state completion applies to (If-Match), review L2. */
  private static Map<String, Object> bound(String ifMatch, CompletionRequest request) {
    Map<String, Object> sent = new LinkedHashMap<>();
    if (request.resultsFingerprint() != null) {
      sent.put("resultsFingerprint", request.resultsFingerprint());
    }
    if (request.despiteUnreadEvidence() != null) {
      sent.put("despiteUnreadEvidence", request.despiteUnreadEvidence());
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("ifMatch", ifMatch);
    body.put("request", sent);
    return body;
  }

  private String runtime(PackVersion pack) {
    return packs
        .runtimeFor(pack)
        .orElseThrow(() ->
            ApiException.conflict(
                "NO_RULES_RUNTIME", "No registered rules runtime satisfies the pack version"));
  }

  private String pins(String runtime) {
    Map<String, Object> pins = new LinkedHashMap<>();
    pins.put("rulesRuntime", runtime);
    pins.put("knowledgeVersion", null);
    pins.put("workflowVersion", Lifecycle.WORKFLOW_VERSION);
    pins.put("promptSetVersion", null);
    pins.put("modelConfiguration", null);
    pins.put("dlpRecogniserVersion", DlpRuleset.packaged().version());
    return json.writeValueAsString(pins);
  }

  /** Entitlement is checked whenever a pack version is pinned (review L10). */
  private void requireEntitled(String packId) {
    if (!packs.entitled(packId)) {
      throw ApiException.forbidden("PACK_NOT_ENTITLED", "The tenant is not entitled to the pack");
    }
  }

  private static void requireProduct(VersionRow row) {
    if (!TenantContextHolder.require().canAccess(row.productId(), row.assessmentId())) {
      throw ApiException.notFound();
    }
  }

  private void requireText(String text) {
    List<Map<String, String>> violations = guardrails.freeText(text);
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
  }

  /** Bound to the version number too (review L1): another version's ETag never matches. */
  static String etag(VersionRow row) {
    return "\"av-" + row.versionNo() + "-" + row.rowVersion() + "\"";
  }

  private static void requireEtag(VersionRow row, String ifMatch) {
    Matcher m = ifMatch == null ? null : ETAG.matcher(ifMatch);
    if (m == null
        || !m.matches()
        || Integer.parseInt(m.group(1)) != row.versionNo()
        || Long.parseLong(m.group(2)) != row.rowVersion()) {
      throw preconditionFailed();
    }
  }

  private static ApiException edgeRefused(String from, String to) {
    return ApiException.rejected(
        "The lifecycle transition is not allowed",
        List.of(
            Map.of(
                "code",
                "LIFECYCLE_EDGE_NOT_ALLOWED",
                "message",
                "No transition from " + from + " to " + to)));
  }

  static ApiException preconditionFailed() {
    return new ApiException(
        HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED", "The assessment has changed");
  }

  private static Map<String, Object> scopeView(ScopeRow s, Map<String, String> labels) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("scopeDecisionId", s.id().toString());
    view.put("componentRef", s.componentRef());
    view.put("category", s.category());
    view.put("categoryLabel", ScopeCategoryLabels.of(s, labels));
    view.put("decision", s.decision());
    view.put("justification", s.justification());
    view.put("source", s.source());
    view.put("evidenceIds", new ArrayList<>());
    view.put("approvalState", s.approvalState());
    view.put("reviewId", s.reviewId() == null ? null : s.reviewId().toString());
    return view;
  }
}
