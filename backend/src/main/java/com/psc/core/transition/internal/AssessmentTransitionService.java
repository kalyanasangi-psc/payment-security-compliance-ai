package com.psc.core.transition.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AssessmentTransitions;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.Lifecycle;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.LifecycleConditions.Condition;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.ScopeCategoryChoice;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.persistence.AssessmentStateStore;
import com.psc.core.transition.internal.persistence.AssessmentStateStore.ScopeRow;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** {@link AssessmentTransitions}: checks, writes and records each change in one transaction. */
@Service
class AssessmentTransitionService implements AssessmentTransitions {

  private static final String PROPOSE = "proposeScopeDecision";
  private static final Set<String> SCOPE_STATES = Set.of("scoping", "scope_review");

  private final AssessmentStateStore store;
  // The conditions are about requirements, reviews and reports, which use this module themselves.
  private final ObjectProvider<LifecycleConditions> conditions;
  private final VersionLookup versions;
  private final PackCatalogue packs;
  private final Guardrails guardrails;
  private final RulePreviews rules;
  private final CustomerFacts customer;
  private final ReviewTasks reviews;
  private final Outbox outbox;
  private final AuditLog audit;
  private final JsonMapper json;

  AssessmentTransitionService(
      AssessmentStateStore store,
      ObjectProvider<LifecycleConditions> conditions,
      VersionLookup versions,
      PackCatalogue packs,
      Guardrails guardrails,
      RulePreviews rules,
      CustomerFacts customer,
      ReviewTasks reviews,
      Outbox outbox,
      AuditLog audit,
      JsonMapper json) {
    this.store = store;
    this.conditions = conditions;
    this.versions = versions;
    this.packs = packs;
    this.guardrails = guardrails;
    this.rules = rules;
    this.customer = customer;
    this.reviews = reviews;
    this.outbox = outbox;
    this.audit = audit;
    this.json = json;
  }

  // ---------- Lifecycle ----------

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void take(Step step, Runnable before) {
    VersionContext version = step.version();
    String from = version.lifecycleState();
    String to = step.to();
    boolean cancelled = Lifecycle.CANCELLED.equals(to);
    boolean completed = Lifecycle.APPROVED.equals(to);
    if (version.immutable() && !(Lifecycle.APPROVED.equals(from) && Lifecycle.edge(from, to))) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    boolean edge =
        cancelled
            ? !Lifecycle.FINAL.contains(from)
            : completed ? Lifecycle.COMPLETED_FROM.equals(from) : Lifecycle.edge(from, to);
    if (!edge) {
      throw ApiException.rejected(
          "The lifecycle transition is not allowed",
          List.of(
              Map.of(
                  "code",
                  "LIFECYCLE_EDGE_NOT_ALLOWED",
                  "message",
                  "No transition from " + from + " to " + to)));
    }
    List<Condition> checked =
        cancelled
            ? List.of(Condition.met("cancellation"))
            : conditions.getObject().evaluate(version, to);
    List<Map<String, String>> blocking = LifecycleConditions.blocking(checked);
    if (!blocking.isEmpty()) {
      refused(
          step.action(),
          version.versionId(),
          Map.of("from", from, "to", to, "reasons", codes(blocking)));
      throw ApiException.rejected(
          completed ? "Completion is blocked" : "Lifecycle exit conditions are not met", blocking);
    }
    requireText(step.rationale());
    before.run();
    store.applyLifecycle(
        version.versionId(),
        version.rowVersion(),
        to,
        me(),
        step.rationale(),
        json.writeValueAsString(checked.stream().map(Condition::asMap).toList()));
    outbox.append(
        "assessment.lifecycle_changed",
        "assessment_version",
        version.versionId().toString(),
        List.of(version.assessmentId().toString()));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public int createNext(NextVersion next) {
    return store.createNext(next);
  }

  // ---------- Scope ----------

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID propose(ScopeProposal proposal) {
    final UUID me = me();
    UUID versionId = proposal.version().versionId();
    // Share lock: serialised with lifecycle steps and completion (review L6); read again under it.
    versions.lockShared(versionId);
    VersionContext version = versions.byId(versionId).orElseThrow(ApiException::notFound);
    if (version.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // The pinned pack version must still verify (ADR-0033 amendment 2).
    packs.version(version.packVersionId());
    if (!SCOPE_STATES.contains(version.lifecycleState())) {
      throw ApiException.conflict(
          "LIFECYCLE_STATE", "Scope decisions are proposed during scoping or scope review");
    }
    // The name goes into the audit trail, so it is checked before anything is recorded.
    requireText(proposal.component());
    store.lockScope(versionId);
    String component = knownName(versionId, proposal.component());
    String decision = proposal.decision();
    List<Map<String, String>> violations =
        guardrails.scopeDecision(decision, proposal.justification());
    if (!violations.isEmpty()) {
      throw refusedScope(version, component, violations);
    }
    Optional<ScopeRow> prior = store.lockLive(versionId, component);
    boolean ai = proposal.agentRunId() != null;
    if (ai) {
      requireNotHuman(version, component, proposal.agentRunId(), prior);
      requireRuleResult(version, component, decision);
    }
    String category = category(version, component, proposal.category(), decision, ai);
    store.live(versionId).stream()
        .filter(live -> component.equalsIgnoreCase(live.component()))
        .forEach(
            live -> reviews.cancel(versionId, ReviewKind.SCOPE_APPROVAL, live.id().toString()));
    UUID id = UUID.randomUUID();
    UUID review =
        "out".equals(decision)
            ? reviews.raise(
                new ReviewTasks.NewTask(
                    version.assessmentId(),
                    versionId,
                    version.productId(),
                    ReviewKind.SCOPE_APPROVAL,
                    "scope_decision",
                    id.toString(),
                    me,
                    Map.of("componentRef", component)))
            : null;
    Optional<UUID> replaced =
        store.recordScope(
            id,
            versionId,
            component,
            category,
            decision,
            proposal.justification(),
            me,
            proposal.agentRunId(),
            proposal.citationsJson(),
            review);
    // Somebody else decided in between: their review would stay open with nobody able to close it.
    if (!replaced.equals(prior.map(ScopeRow::id))) {
      throw ApiException.conflict(
          "SCOPE_DECISION_CHANGED", "Somebody has just decided on this component; look again");
    }
    outbox.append(
        "scope_decision.proposed",
        "scope_decision",
        id.toString(),
        List.of(version.assessmentId().toString()));
    audit.record(
        PROPOSE,
        AuditOutcome.SUCCESS,
        "scope_decision",
        id.toString(),
        details(component, decision, category, proposal.agentRunId()));
    return id;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void decide(UUID versionId, UUID scopeDecisionId, UUID reviewId, boolean approve) {
    if (versions.lockShared(versionId)) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    ScopeRow scope =
        store
            .lock(scopeDecisionId)
            .filter(s -> s.versionId().equals(versionId))
            .orElseThrow(ApiException::notFound);
    if (!"pending".equals(scope.approvalState())) {
      throw ApiException.conflict("SCOPE_DECISION_DECIDED", "The scope decision is not pending");
    }
    if (approve
        && "ai".equals(scope.source())
        && !"investigate".equals(ruleResult(versionId, scope.component()))) {
      throw ApiException.conflict(
          "REVIEW_SUBJECT_CHANGED",
          "The facts behind this proposal changed: the pack's rules no longer lead to it");
    }
    store.decideScope(scopeDecisionId, reviewId, approve);
  }

  /**
   * An AI proposal never takes the place of a human decision or an accepted one, and so never
   * cancels a review a person raised (security review 1.6a H1).
   */
  private void requireNotHuman(
      VersionContext version, String component, UUID agentRunId, Optional<ScopeRow> prior) {
    boolean owned =
        prior
            .filter(p ->
                !"ai".equals(p.source())
                    || Set.of("accepted", "rejected").contains(p.approvalState()))
            .isPresent();
    if (owned) {
      refused(
          PROPOSE,
          version.versionId(),
          Map.of(
              "componentRef",
              component,
              "reason",
              "scope_decision_human_owned",
              "agentRunId",
              agentRunId.toString()));
      throw ApiException.conflict(
          "SCOPE_DECISION_HUMAN_OWNED",
          "A person's or an accepted decision for this component is not replaced by the AI");
    }
  }

  /** The AI explains what the pack's scope rules say of confirmed facts; it never chooses. */
  private void requireRuleResult(VersionContext version, String component, String decision) {
    if (!("in".equals(decision) ? "in_scope" : "investigate")
        .equals(ruleResult(version.versionId(), component))) {
      throw refusedScope(
          version,
          component,
          List.of(
              Map.of(
                  "code",
                  "AI_RESULT_NOT_FROM_RULES",
                  "message",
                  "The decision does not follow from the pack's rules and the confirmed facts")));
    }
  }

  private String ruleResult(UUID versionId, String component) {
    return rules
        .scopeOf(versions.byId(versionId).orElseThrow(ApiException::notFound), List.of(component))
        .get(component);
  }

  /** The category from the pinned pack, or a refusal before anything is written. */
  private String category(
      VersionContext version, String component, String chosen, String decision, boolean ai) {
    List<PackCatalogue.ScopeCategory> declared = packs.scopeCategories(version.packVersionId());
    ScopeCategoryChoice choice =
        ai
            ? ScopeCategoryChoice.ofAi(declared, decision)
            : ScopeCategoryChoice.ofPerson(declared, chosen, decision);
    if (choice.refusal() != null) {
      throw refusedScope(
          version,
          component,
          List.of(Map.of("code", choice.refusal(), "message", choice.message())));
    }
    // It is stored and audited, so it is checked like every other text, though a pack names it.
    requireText(choice.category());
    return choice.category();
  }

  /** The component as it is already known here, whatever the capitals, so that it is one thing. */
  private String knownName(UUID versionId, String component) {
    return Stream.concat(
            store.live(versionId).stream().map(ScopeRow::component),
            customer.components(versionId).keySet().stream())
        .filter(component::equalsIgnoreCase)
        .findFirst()
        .orElse(component);
  }

  /** For the audit trail; what a decision does not have is left out. */
  private static Map<String, String> details(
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

  private ApiException refusedScope(
      VersionContext version, String component, List<Map<String, String>> violations) {
    refused(
        PROPOSE,
        version.versionId(),
        Map.of("componentRef", component, "reasons", codes(violations)));
    return ApiException.rejected("Rejected by compliance guardrails", violations);
  }

  private void refused(String action, UUID versionId, Map<String, String> details) {
    audit.recordIndependently(
        action, AuditOutcome.DENIED, "assessment_version", versionId.toString(), details);
  }

  private static String codes(List<Map<String, String>> violations) {
    return violations.stream().map(v -> v.get("code")).collect(Collectors.joining(","));
  }

  private void requireText(String text) {
    List<Map<String, String>> violations = text == null ? List.of() : guardrails.freeText(text);
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
