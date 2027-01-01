package com.psc.core.assessment.internal;

import com.psc.core.architecture.Architectures;
import com.psc.core.assessment.TestPreparation;
import com.psc.core.assessment.internal.AssessmentController.CompletionRequest;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.assessment.internal.persistence.ProfileStore;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.evidence.EvidenceCoverage;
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
import com.psc.core.transition.AssessmentTransitions;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.Lifecycle;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.ScopeCategoryChoice;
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

  /** As {@code getArchitectureVersion}. */
  static final Set<Role> READS_ARCHITECTURE =
      Set.of(
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR);

  private static final Set<String> BEFORE_PROFILE =
      Set.of("created", "discovery", "profile_confirmation");

  private static final Set<Role> CANCELLERS = Set.of(Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER);

  private final AssessmentStore store;
  private final PackCatalogue packs;
  private final ProductDirectory products;
  private final RequirementStatuses statuses;
  private final Guardrails guardrails;
  private final ReviewTasks reviews;
  private final LifecycleConditions conditions;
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
  private final EvidenceCoverage evidenceCoverage;
  private final AssessmentTransitions transitions;
  private final EvidencePlans plans;
  private final Profiles profiles;

  AssessmentService(
      AssessmentStore store,
      PackCatalogue packs,
      ProductDirectory products,
      RequirementStatuses statuses,
      Guardrails guardrails,
      ReviewTasks reviews,
      LifecycleConditions conditions,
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
      EvidenceCoverage evidenceCoverage,
      AssessmentTransitions transitions,
      EvidencePlans plans,
      Profiles profiles) {
    this.store = store;
    this.packs = packs;
    this.products = products;
    this.statuses = statuses;
    this.guardrails = guardrails;
    this.reviews = reviews;
    this.conditions = conditions;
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
    this.evidenceCoverage = evidenceCoverage;
    this.transitions = transitions;
    this.plans = plans;
    this.profiles = profiles;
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
    view.put(
        "architectureVersionId",
        profiles.architecture(row.versionId()).map(UUID::toString).orElse(null));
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

  /** Deterministic counters ({@code Coverage}, FR-COV-02); null is not known yet. */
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
    EvidenceCoverage.Counters e = evidenceCoverage.counters(row.versionId());
    view.put("requiredEvidence", e.requiredEvidence());
    view.put("collectedEvidence", e.collectedEvidence());
    view.put("validatedEvidence", e.validatedEvidence());
    view.put("requiredTests", e.requiredTests());
    view.put("completedTests", e.completedTests());
    view.put("blockedTests", e.blockedTests());
    view.put("requiredInterviews", e.requiredInterviews());
    view.put("heldInterviews", e.heldInterviews());
    view.put("requiredObservations", e.requiredObservations());
    view.put("madeObservations", e.madeObservations());
    view.put("requiredSpecialistReviews", e.requiredSpecialistReviews());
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
          new NextStep(Lifecycle.APPROVED, true, blockers(row, Lifecycle.APPROVED, unusable)));
    }
    for (String to : Lifecycle.next(state)) {
      steps.add(new NextStep(to, false, blockers(row, to, unusable)));
    }
    return new Progress(
        state,
        cancellable,
        steps,
        statuses.results(row.versionId()),
        row.immutable() || pack.integrityFailed() ? List.of() : unread(row));
  }

  private List<Map<String, String>> blockers(
      VersionRow row, String to, List<Map<String, String>> unusable) {
    return unusable.isEmpty()
        ? LifecycleConditions.blocking(conditions.evaluate(AssessmentVersions.context(row), to))
        : unusable;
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

  @Transactional(propagation = Propagation.MANDATORY)
  List<Map<String, Object>> scopeDecisions(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    Map<String, String> labels = packs.scopeCategoryLabels(row.packVersionId());
    List<ScopeRow> live = store.liveScopeDecisions(row.versionId());
    Surroundings around = surroundings(row.versionId(), live);
    return live.stream().map(s -> scopeView(s, labels, around)).toList();
  }

  /** What belongs to a scope decision but is not stored with it. */
  private record Surroundings(
      Map<String, Architectures.Component> components,
      Set<String> inScope,
      List<ProfileStore.Attached> evidence) {

    /** Components in scope that this one is connected with in the fixed architecture. */
    List<String> connectedInScope(String component) {
      Architectures.Component c = components.get(component);
      return c == null ? List.of() : c.connectedTo().stream().filter(inScope::contains).toList();
    }

    List<String> dataTypes(String component) {
      Architectures.Component c = components.get(component);
      return c == null ? List.of() : c.dataTypes();
    }

    List<ProfileStore.Attached> evidenceOf(UUID decisionId) {
      return evidence.stream().filter(a -> a.decisionId().equals(decisionId)).toList();
    }
  }

  private Surroundings surroundings(UUID versionId, List<ScopeRow> live) {
    Set<String> inScope = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    live.stream()
        .filter(s -> "in".equals(s.decision()))
        .forEach(s -> inScope.add(s.componentRef()));
    // Who may not read the architecture does not learn from it here either.
    return new Surroundings(
        TenantContextHolder.require().hasAnyRole(READS_ARCHITECTURE)
            ? profiles.components(versionId)
            : Map.of(),
        inScope,
        profiles.attached(versionId));
  }

  // ---------- Profile (FR-ARCH-05, FR-ARCH-06, FR-CONT-03) ----------

  /** What the assessment rests on, and what a change since then concerns. */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> profile(UUID assessmentId) {
    VersionRow row = visible(assessmentId);
    return profileView(row, profiles.impact(row));
  }

  private Map<String, Object> profileView(VersionRow row, Profiles.Impact impact) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("architecture", architectureView(impact.pinned()));
    view.put("latestArchitecture", architectureView(impact.latest()));
    view.put("current", impact.current());
    view.put("changedFacts", impact.facts());
    view.put("affectedComponents", impact.components());
    view.put(
        "affectedScopeDecisions",
        impact.decisions().stream()
            .map(d ->
                Map.of(
                    "scopeDecisionId",
                    d.id().toString(),
                    "componentRef",
                    d.componentRef(),
                    "decision",
                    d.decision()))
            .toList());
    view.put("affectedRequirements", impact.requirements());
    view.put("undecidedComponents", profiles.undecided(row.versionId()));
    return view;
  }

  private static Map<String, Object> architectureView(Architectures.Confirmed version) {
    return version == null
        ? null
        : Map.of(
            "architectureVersionId",
            version.architectureVersionId().toString(),
            "versionNo",
            version.versionNo());
  }

  /** {@code seen} is the architecture version whose consequences the person was shown. */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> updateProfile(UUID assessmentId, UUID seen) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    visible(assessmentId);
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    if (row.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    if (BEFORE_PROFILE.contains(row.lifecycleState())) {
      throw ApiException.conflict(
          "LIFECYCLE_STATE", "The profile is fixed when it is confirmed for the first time");
    }
    packs.version(row.packVersionId());
    Profiles.Impact impact = profiles.fix(row, me);
    if (!impact.latest().architectureVersionId().equals(seen)) {
      throw ApiException.conflict(
          "ARCHITECTURE_OUTDATED", "A newer architecture version is confirmed by now");
    }
    audit.record(
        "updateAssessmentProfile",
        AuditOutcome.SUCCESS,
        "assessment_version",
        row.versionId().toString(),
        Map.of(
            "architectureVersionId",
            seen.toString(),
            "changedFacts",
            String.join(",", impact.facts()),
            "scopeDecisions",
            String.valueOf(impact.decisions().size()),
            "requirements",
            String.valueOf(impact.requirements().size())));
    return profileView(row, profiles.impact(row));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  void fixProfile(ReviewTasks.Task task, UUID by) {
    VersionRow row = store.byVersionId(task.versionId()).orElseThrow(ApiException::notFound);
    if (!profiles.asProposed(row, task.payload())) {
      throw ApiException.rejected(
          "The profile changed since it was submitted",
          List.of(
              Map.of(
                  "code",
                  "PROFILE_CHANGED",
                  "message",
                  "The architecture or the facts changed since this was asked. Go back to discovery"
                      + " and submit the profile again")));
    }
    Profiles.Impact fixed = profiles.fix(row, by);
    if (!fixed
        .latest()
        .architectureVersionId()
        .toString()
        .equals(task.payload().path("architecture").asString())) {
      // Somebody confirmed a newer one in this very moment.
      throw ApiException.conflict(
          "ARCHITECTURE_OUTDATED", "A newer architecture version is confirmed by now");
    }
  }

  /** Attaches accepted evidence to a decision that leaves a component out (FR-SCOPE-02). */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> addScopeEvidence(UUID assessmentId, UUID decisionId, List<UUID> evidenceIds) {
    Map<String, Object> view = attachEvidence(assessmentId, decisionId, evidenceIds);
    // Whoever has the approval open did not see this evidence.
    store
        .current(assessmentId)
        .ifPresent(
            v -> reviews.renew(v.versionId(), ReviewKind.SCOPE_APPROVAL, decisionId.toString()));
    return view;
  }

  private Map<String, Object> attachEvidence(
      UUID assessmentId, UUID decisionId, List<UUID> evidenceIds) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    visible(assessmentId);
    // Against decisions about the same exclusion, which take the shared lock.
    VersionRow row = store.lockCurrent(assessmentId).orElseThrow(ApiException::notFound);
    if (row.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    List<ScopeRow> live = store.liveScopeDecisions(row.versionId());
    ScopeRow decision =
        live.stream()
            .filter(s -> s.id().equals(decisionId))
            .findFirst()
            .orElseThrow(ApiException::notFound);
    if (!"out".equals(decision.decision())
        || !Set.of("pending", "accepted").contains(decision.approvalState())) {
      throw ApiException.conflict(
          "SCOPE_EVIDENCE_NOT_NEEDED",
          "Only a component that is out of scope, and not refused, takes evidence");
    }
    profiles.attach(row, decision, evidenceIds, me);
    audit.record(
        "addScopeEvidence",
        AuditOutcome.SUCCESS,
        "scope_decision",
        decisionId.toString(),
        Map.of("evidenceIds", String.join(",", evidenceIds.stream().map(UUID::toString).toList())));
    return scopeView(
        decision,
        packs.scopeCategoryLabels(row.packVersionId()),
        surroundings(row.versionId(), live));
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
    store.insertFirstVersion(versionId, assessmentId, runtime, pins(runtime), me, pack.versionId());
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
    boolean cancelled = Lifecycle.CANCELLED.equals(to);
    if (cancelled) {
      if (!Lifecycle.FINAL.contains(from)
          && (!context.tenantWide() || !context.hasAnyRole(CANCELLERS))) {
        throw ApiException.forbidden(
            "NOT_ELIGIBLE", "Cancellation needs a tenant-wide administrator or compliance manager");
      }
    } else {
      // The pinned pack version must still verify, before anything is written (ADR-0033 amd. 2).
      // Cancellation uses no pack content, so an assessment whose pack fails verification can
      // still be cancelled (ADR-0033 amd. 3).
      packs.version(row.packVersionId());
      if (Lifecycle.edge(from, to) && !row.immutable()) {
        plans.prepare(row.versionId());
      }
      if (WITH_TESTS.contains(from) && !row.immutable() && Lifecycle.edge(from, to)) {
        tests.refresh(row.versionId());
      }
    }
    transitions.take(
        new AssessmentTransitions.Step(
            "transitionAssessmentLifecycle", AssessmentVersions.context(row), to, rationale),
        () -> {
          if (cancelled) {
            tests.close(row.versionId());
            reviews.cancelLive(row.versionId());
          }
        });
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
              profiles.proposal(row)));
    }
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
    packs.version(row.packVersionId()).orElseThrow();
    plans.prepare(row.versionId());
    transitions.take(
        new AssessmentTransitions.Step(
            "requestCompletion", AssessmentVersions.context(row), Lifecycle.APPROVED, null),
        () -> details.put("unreadEvidence", finish(row, fingerprint, despiteUnread)));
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

  /** What a completion rests on must still be as it was shown; how many files nobody read. */
  private String finish(VersionRow row, String fingerprint, boolean despiteUnread) {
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
    tests.close(row.versionId());
    return Integer.toString(unread);
  }

  // ---------- Scope decisions ----------

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> proposeScope(
      UUID assessmentId,
      String componentRef,
      String category,
      String decision,
      String justification,
      List<UUID> evidenceIds) {
    if (!"out".equals(decision) && !evidenceIds.isEmpty()) {
      throw ApiException.badRequest(
          "INVALID_REQUEST", "Evidence is attached to what is out of scope only");
    }
    Map<String, Object> made =
        proposeScope(assessmentId, componentRef, category, decision, justification, null, "[]");
    return evidenceIds.isEmpty()
        ? made
        : attachEvidence(
            assessmentId, UUID.fromString((String) made.get("scopeDecisionId")), evidenceIds);
  }

  /**
   * Proposes a scope decision; {@code agentRunId} is set for AI proposals (source {@code ai},
   * proposer = the run's initiating principal, who then may not approve the exclusion). {@code
   * citationsJson} keeps its lineage (L5); {@code category} is the person's. The transition service
   * checks it.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> proposeScope(
      UUID assessmentId,
      String component,
      String category,
      String decision,
      String justification,
      UUID agentRunId,
      String citationsJson) {
    VersionRow row = visible(assessmentId);
    UUID id =
        transitions.propose(
            new AssessmentTransitions.ScopeProposal(
                AssessmentVersions.context(row),
                component,
                category,
                decision,
                justification,
                agentRunId,
                citationsJson));
    return scopeView(
        store.scopeDecision(id).orElseThrow(),
        packs.scopeCategoryLabels(row.packVersionId()),
        surroundings(row.versionId(), store.liveScopeDecisions(row.versionId())));
  }

  private String scopeResult(UUID versionId, String component) {
    return rules
        .scopeOf(versions.byId(versionId).orElseThrow(ApiException::notFound), List.of(component))
        .get(component);
  }

  /** Components with a scope decision in force, whatever their capitals. */
  @Transactional(propagation = Propagation.MANDATORY)
  Set<String> decidedComponents(UUID versionId) {
    Set<String> decided = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    store.liveScopeDecisions(versionId).forEach(s -> decided.add(s.componentRef()));
    return decided;
  }

  /**
   * Who may not approve a scope decision or confirm it again (G15): whoever proposed it, recorded
   * facts that scope rules can use for its component, recorded or confirmed what the architecture
   * says of it, or attached or contributed its evidence.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Set<UUID> conflicted(ReviewTasks.Task task) {
    if (task.kind() == ReviewKind.CHANGE_CONFIRMATION
        && Profiles.REQUIREMENT.equals(task.subjectType())) {
      Set<UUID> people =
          new java.util.HashSet<>(
              statuses.conflicted(
                  task.versionId(),
                  task.subjectRef(),
                  task.payload().path("dimension").asString()));
      people.addAll(askers(task));
      return people;
    }
    if (!Profiles.SCOPE_DECISION.equals(task.subjectType())) {
      return Set.of();
    }
    return store
        .scopeDecision(UUID.fromString(task.subjectRef()))
        .map(s -> {
          Set<UUID> people =
              new java.util.HashSet<>(
                  customer.componentDeclarants(task.versionId(), s.componentRef()));
          people.addAll(customer.environmentDeclarants(task.versionId()));
          people.addAll(profiles.authors(task.versionId(), task.payload(), s.componentRef()));
          people.addAll(askers(task));
          people.add(s.proposedBy());
          for (ProfileStore.Attached a : profiles.attached(task.versionId())) {
            if (a.decisionId().equals(s.id())) {
              people.add(a.addedBy());
              people.addAll(a.contributedBy());
            }
          }
          return people;
        })
        .orElse(Set.of());
  }

  private static List<UUID> askers(ReviewTasks.Task task) {
    return texts(task, "askedBy").stream().map(UUID::fromString).toList();
  }

  /** An exclusion is confirmed again only with evidence that still counts. */
  @Transactional(propagation = Propagation.MANDATORY)
  void requireStillSupported(ReviewTasks.Task task) {
    if (Profiles.SCOPE_DECISION.equals(task.subjectType())
        && store
            .scopeDecision(UUID.fromString(task.subjectRef()))
            .filter(s -> profiles.withoutEvidence(task.versionId()).contains(s.componentRef()))
            .isPresent()) {
      throw ApiException.rejected(
          "The exclusion has no evidence that counts",
          List.of(
              Map.of(
                  "code",
                  "SCOPE_EVIDENCE_MISSING",
                  "message",
                  "Attach accepted, current evidence before this is confirmed again")));
    }
  }

  /** What a reviewer of one of this module's tasks decides. */
  @Transactional(propagation = Propagation.MANDATORY)
  ReviewOutcomes.Subject describe(ReviewTasks.Task task) {
    VersionRow row = store.byVersionId(task.versionId()).orElseThrow(ApiException::notFound);
    PackVersion pack = packs.pinned(row.packVersionId()).orElseThrow().version();
    List<ReviewOutcomes.Detail> details = new ArrayList<>();
    if (task.kind() == ReviewKind.CHANGE_CONFIRMATION) {
      changed(task, details);
      if (Profiles.REQUIREMENT.equals(task.subjectType())) {
        details.add(
            new ReviewOutcomes.Detail(
                task.payload().path("dimension").asString(),
                task.payload().path("value").asString()));
        return new ReviewOutcomes.Subject(task.subjectRef(), details);
      }
    }
    if (task.kind() == ReviewKind.PROFILE_CONFIRMATION && task.payload().has("architecture")) {
      details.add(
          new ReviewOutcomes.Detail(
              "architecture_version", task.payload().path("versionNo").asString()));
      addReadable(
          details,
          "components",
          profiles.componentNames(UUID.fromString(task.payload().path("architecture").asString())));
      addReadable(
          details,
          "confirmed_facts",
          task.payload()
              .path("facts")
              .propertyStream()
              .map(f -> f.getKey().replace('_', ' ') + ": " + f.getValue().asString())
              .toList());
    }
    if (Profiles.SCOPE_DECISION.equals(task.subjectType())) {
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
      Surroundings around =
          surroundings(row.versionId(), store.liveScopeDecisions(row.versionId()));
      addList(details, "connected_in_scope", around.connectedInScope(scope.componentRef()));
      addList(details, "data_types", around.dataTypes(scope.componentRef()));
      if ("out".equals(scope.decision())) {
        List<String> files =
            around.evidenceOf(scope.id()).stream()
                .filter(ProfileStore.Attached::counts)
                .map(ProfileStore.Attached::fileName)
                .toList();
        details.add(
            new ReviewOutcomes.Detail(
                "scope_evidence", files.isEmpty() ? "none" : String.join(", ", files)));
      }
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

  /** What changed since the decision, for the person who confirms it again. */
  private static void changed(ReviewTasks.Task task, List<ReviewOutcomes.Detail> details) {
    for (String cause : List.of("components", "facts")) {
      addReadable(details, "changed_" + cause, texts(task, cause));
    }
    if (task.payload().path("evidence").asBoolean(false)) {
      details.add(new ReviewOutcomes.Detail("changed_evidence", "new_evidence"));
    }
  }

  private static List<String> texts(ReviewTasks.Task task, String field) {
    return task.payload().path(field).valueStream().map(v -> v.asString()).toList();
  }

  /** Whoever may not read the architecture learns how many there are, not which. */
  private static void addReadable(
      List<ReviewOutcomes.Detail> details, String name, List<String> values) {
    boolean reads = TenantContextHolder.require().hasAnyRole(READS_ARCHITECTURE);
    addList(
        details,
        name,
        reads || values.isEmpty() ? values : List.of(Integer.toString(values.size())));
  }

  private static void addList(
      List<ReviewOutcomes.Detail> details, String name, List<String> values) {
    if (!values.isEmpty()) {
      details.add(new ReviewOutcomes.Detail(name, String.join(", ", values)));
    }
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
  void createApprovedVersion(ReviewTasks.Task task) {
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
    UUID versionId = UUID.randomUUID();
    int next =
        transitions.createNext(
            new AssessmentTransitions.NextVersion(
                task.reviewId(),
                versionId,
                runtime,
                pins(runtime),
                "Approved new version (review " + task.reviewId() + ")"));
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

  static ApiException preconditionFailed() {
    return new ApiException(
        HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED", "The assessment has changed");
  }

  private static Map<String, Object> scopeView(
      ScopeRow s, Map<String, String> labels, Surroundings around) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("scopeDecisionId", s.id().toString());
    view.put("componentRef", s.componentRef());
    view.put("category", s.category());
    view.put("categoryLabel", ScopeCategoryLabels.of(s, labels));
    view.put("decision", s.decision());
    view.put("justification", s.justification());
    view.put("source", s.source());
    view.put(
        "evidenceIds",
        around.evidenceOf(s.id()).stream()
            .filter(ProfileStore.Attached::counts)
            .map(a -> a.evidenceId().toString())
            .toList());
    view.put("connectedInScope", around.connectedInScope(s.componentRef()));
    view.put("dataTypes", around.dataTypes(s.componentRef()));
    view.put("approvalState", s.approvalState());
    view.put("reviewId", s.reviewId() == null ? null : s.reviewId().toString());
    return view;
  }
}
