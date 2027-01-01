package com.psc.core.transition.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.rulesruntime.RuleEvaluations;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Reasons;
import com.psc.core.transition.ClosureEvidence;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.EvidenceFacts.EvidenceBasis;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.TestRecords;
import com.psc.core.transition.Verifications;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.CurrentStatus;
import com.psc.core.transition.internal.guard.G13RestrictedVocabulary;
import com.psc.core.transition.internal.guard.G15SegregationOfDuties;
import com.psc.core.transition.internal.guard.GuardContext;
import com.psc.core.transition.internal.guard.GuardrailEngine;
import com.psc.core.transition.internal.guard.GuardrailEngine.Verdict;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.guard.RuleOutcome;
import com.psc.core.transition.internal.guard.Source;
import com.psc.core.transition.internal.guard.Violation;
import com.psc.core.transition.internal.guard.Vocabulary;
import com.psc.core.transition.internal.persistence.StatusStore;
import com.psc.core.transition.internal.persistence.StatusStore.ProposalRecord;
import com.psc.core.transition.internal.persistence.StatusStore.Write;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The transition service (LLD section 3): every requirement status change, from any caller, is
 * locked, checked against the pinned rules and the guardrails, written with history, and recorded
 * in the outbox and audit trail in one transaction.
 */
@Service
public class TransitionService implements RulePreviews {

  /** Result for the API ({@code TransitionVerdict}). */
  public record Outcome(
      String verdict,
      String resultingValue,
      UUID reviewId,
      List<Map<String, String>> violations,
      long rowVersion) {}

  static final Set<String> CONCLUSIVE = Set.of("satisfied", "not_satisfied", "not_applicable");

  /** Results nobody can accept: a person decides them by saying the same (V40, sign-off). */
  private static final Set<String> CONFIRMED_BY_REPEATING =
      Set.of("insufficient_evidence", "missing_evidence");

  /** A finding rests on the evidence judgement too: both authors are conflicted (review L7). */
  static final List<String> CONCLUSION_DIMENSIONS =
      List.of(Dimension.FINDING.column(), Dimension.EVIDENCE_VALIDATION.column());

  /** Review kinds that hold an escalated value of a dimension (review M2). */
  private static final Map<Dimension, List<ReviewKind>> ESCALATION_KINDS =
      Map.of(
          Dimension.FINDING,
          List.of(ReviewKind.VERIFICATION_ESCALATION, ReviewKind.FINDING_ACCEPTANCE),
          Dimension.REMEDIATION,
          List.of(ReviewKind.REMEDIATION_CLOSURE));

  /** Questions to people about a requirement, which the AI must not settle. */
  private static final Set<ReviewKind> REQUIREMENT_REVIEWS =
      Set.of(
          ReviewKind.NOT_APPLICABLE_APPROVAL,
          ReviewKind.FINDING_ACCEPTANCE,
          ReviewKind.VERIFICATION_ESCALATION,
          ReviewKind.REMEDIATION_CLOSURE,
          ReviewKind.CHANGE_CONFIRMATION);

  private static final Set<String> HUMAN_SOURCES = Set.of("human", "review");

  private static final Set<String> RESOLVED_APPLICABILITY =
      Set.of("applicable", "conditionally_applicable");

  /** Results of applicability rules that leave room for "not applicable". */
  private static final Set<String> NOT_APPLIED = Set.of("investigate", "not_applicable");

  /** Results of scope rules that leave room for an exclusion. */
  private static final Set<String> NOT_IN_SCOPE = Set.of("investigate", "out_of_scope");

  private static final Violation NOT_FROM_RULES =
      new Violation(
          "AI_RESULT_NOT_FROM_RULES",
          "The value does not follow from the pack's rules and the confirmed facts");

  private final StatusStore store;
  private final PackCatalogue catalogue;
  private final RuleEvaluations evaluations;
  private final EvidenceFacts evidence;
  private final CustomerFacts customer;
  private final Verifications verifications;
  private final TestRecords tests;
  private final ClosureEvidence closures;
  private final ReviewTasks reviews;
  private final Outbox outbox;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Clock clock;
  private final EvidencePlans plans;
  private final GuardrailEngine engine = GuardrailEngine.standard();
  private final Vocabulary vocabulary;

  TransitionService(
      StatusStore store,
      PackCatalogue catalogue,
      RuleEvaluations evaluations,
      EvidenceFacts evidence,
      CustomerFacts customer,
      Verifications verifications,
      TestRecords tests,
      ClosureEvidence closures,
      ReviewTasks reviews,
      Outbox outbox,
      AuditLog audit,
      JsonMapper json,
      Clock clock,
      EvidencePlans plans) {
    this.store = store;
    this.catalogue = catalogue;
    this.evaluations = evaluations;
    this.evidence = evidence;
    this.customer = customer;
    this.verifications = verifications;
    this.tests = tests;
    this.closures = closures;
    this.reviews = reviews;
    this.outbox = outbox;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
    this.plans = plans;
    this.vocabulary = Vocabulary.load(json);
  }

  Vocabulary vocabulary() {
    return vocabulary;
  }

  /**
   * Proposes a value like {@link #apply}. While a measure tracks the fix, its status changes only
   * through the measure, so that both always say the same.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome propose(
      String action,
      VersionContext version,
      String requirementId,
      Proposal proposal,
      Long expectedRowVersion,
      UUID reviewId) {
    if (proposal.dimension() == Dimension.REMEDIATION
        && proposal.source() != Source.REVIEW
        && closures.tracked(version.versionId(), requirementId)) {
      throw ApiException.conflict(
          "REMEDIATION_TRACKED", "A measure tracks this fix; change the measure instead");
    }
    return apply(action, version, requirementId, proposal, expectedRowVersion, reviewId);
  }

  /**
   * Proposes a value. {@code expectedRowVersion} is the client's If-Match (null for decisions
   * applied by Core, which read the row under lock); {@code reviewId} links a review decision.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Outcome apply(
      String action,
      VersionContext version,
      String requirementId,
      Proposal proposal,
      Long expectedRowVersion,
      UUID reviewId) {
    if (store.lockVersionShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // Every transition re-verifies the pinned pack version (cached; ADR-0033 amendment 2): a
    // version
    // that fails, for example after its key was removed from the trust store, stops all changes.
    catalogue.version(version.packVersionId());
    if (proposal.dimension() == Dimension.APPLICABILITY) {
      plans.prepare(version.versionId());
    }
    if (claimsSufficiency(proposal) || closes(proposal) || proposal.approvedByReview()) {
      // Answers are recorded under the same lock: none can arrive between the check and the write.
      store.lockRow(version.versionId(), requirementId);
    }
    if (proposal.approvedByReview()
        && conflicted(
                version.versionId(),
                requirementId,
                proposal.dimension().column(),
                store.isConfirmation(reviewId))
            .contains(proposal.author())) {
      // Checked before, but the reviewer may have recorded an answer since (security review M3).
      throw ApiException.forbidden(
          "SOD_VIOLATION", "The reviewer requested or contributed to the reviewed subject");
    }
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (expectedRowVersion != null && expectedRowVersion != current.rowVersion()) {
      throw preconditionFailed();
    }
    Dimension dimension = proposal.dimension();
    if (!dimension.allows(proposal.value())) {
      throw reject(
          action,
          version,
          requirementId,
          List.of(
              new Violation("INVALID_STATUS_VALUE", "The value is not valid for the dimension")));
    }
    // The same finding again is a new conclusion once the evidence of the last one was replaced.
    boolean onNewEvidence =
        dimension == Dimension.FINDING
            && proposal.source() != Source.AI
            && (store.concludedOnReplacedEvidence(version.versionId()).contains(requirementId)
                || store.confirmationOutdated(version.versionId()).contains(requirementId));
    boolean confirms =
        dimension == Dimension.FINDING
            && proposal.source() == Source.HUMAN
            && CONFIRMED_BY_REPEATING.contains(proposal.value())
            && !store.statedByPerson(version.versionId(), requirementId);
    // Saying again that the evidence is missing gives the reason that an older record may lack.
    boolean explains =
        dimension == Dimension.EVIDENCE_VALIDATION
            && proposal.source() == Source.HUMAN
            && "missing".equals(proposal.value());
    if (proposal.value().equals(current.value(dimension))
        && !onNewEvidence
        && !confirms
        && !explains) {
      throw ApiException.conflict("NO_CHANGE", "The requirement already has this value");
    }
    if (proposal.source() == Source.AI) {
      requireAiMayPropose(action, version, current, proposal);
    }
    List<UUID> evaluationIds = new ArrayList<>();
    if (proposal.source() == Source.AI && dimension == Dimension.APPLICABILITY) {
      requireRuleResult(action, version, requirementId, proposal.value(), evaluationIds);
    }
    GuardContext context = context(version, current, proposal, evaluationIds, reviewId);
    Verdict verdict = engine.evaluate(context);
    if (verdict.kind() == Verdict.Kind.REJECTED) {
      throw reject(action, version, requirementId, verdict.reasons());
    }
    UUID proposalId = UUID.randomUUID();
    UUID raised = null;
    if (verdict.kind() == Verdict.Kind.ESCALATED) {
      Map<String, Object> payload = new LinkedHashMap<>();
      payload.put("dimension", dimension.column());
      payload.put("proposedValue", proposal.value());
      payload.put("previousValue", current.value(dimension));
      payload.put("escalatedValue", verdict.resultingValue());
      payload.put("proposalId", proposalId.toString());
      raised =
          reviews.raise(
              new ReviewTasks.NewTask(
                  version.assessmentId(),
                  version.versionId(),
                  version.productId(),
                  verdict.review(),
                  "requirement",
                  requirementId,
                  proposal.author(),
                  payload));
    }
    settleChangeQuestion(version, current, proposal, verdict.resultingValue());
    if (proposal.source() != Source.REVIEW) {
      // A newer conclusion supersedes an escalation still waiting for review (review M2).
      for (ReviewKind kind : ESCALATION_KINDS.getOrDefault(dimension, List.of())) {
        if (raised == null || kind != verdict.review()) {
          reviews.cancel(version.versionId(), kind, requirementId);
        }
      }
    }
    long baseRowVersion = current.rowVersion();
    if (reopensSatisfiedFinding(current, dimension, verdict.resultingValue())) {
      // The Satisfied conclusion no longer rests on its dependencies: reopen it first, with
      // history and acceptance cleared, instead of breaking the database backstop (review M1).
      baseRowVersion =
          write(
              action,
              version,
              new Write(
                  version.versionId(),
                  requirementId,
                  Dimension.FINDING.column(),
                  baseRowVersion,
                  "assessment_in_progress",
                  "assessment_in_progress",
                  "allowed",
                  Source.CORE.code(),
                  proposal.author(),
                  null,
                  reviewId,
                  List.of(),
                  reasonsJson(
                      List.of(
                          new Violation(
                              "DEPENDENT_FINDING_REOPENED",
                              "A dimension the Satisfied finding depends on changed"))),
                  null));
      reviews.cancel(version.versionId(), ReviewKind.FINDING_ACCEPTANCE, requirementId);
      reviews.cancel(version.versionId(), ReviewKind.VERIFICATION_ESCALATION, requirementId);
    }
    store.insertProposal(
        new ProposalRecord(
            proposalId,
            version.versionId(),
            requirementId,
            dimension.column(),
            proposal.value(),
            proposal.rationale(),
            proposal.evidenceIds(),
            proposal.source().code(),
            proposal.author(),
            verdict.kind().code(),
            verdict.resultingValue(),
            raised));
    long rowVersion =
        write(
            action,
            version,
            new Write(
                version.versionId(),
                requirementId,
                dimension.column(),
                baseRowVersion,
                verdict.resultingValue(),
                proposal.value(),
                verdict.kind().code(),
                proposal.source().code(),
                proposal.author(),
                proposalId,
                reviewId != null ? reviewId : raised,
                evaluationIds,
                reasonsJson(verdict.reasons()),
                "satisfied".equals(verdict.resultingValue())
                    ? context.verification().orElse(null)
                    : null));
    if (dimension == Dimension.APPLICABILITY) {
      // The plan follows in the same transaction (ADR-0025 section 7).
      plans.reconcile(version.versionId());
    }
    if (raised != null && dimension == Dimension.APPLICABILITY) {
      rowVersion = approval(version, requirementId, rowVersion, "pending", proposal, raised);
    }
    outbox.append(
        "requirement.status_changed",
        "requirement_status",
        version.versionId() + "/" + requirementId,
        List.of(version.assessmentId().toString()));
    Map<String, String> details = new HashMap<>();
    details.put("requirementId", requirementId);
    details.put("dimension", dimension.column());
    details.put("proposed", proposal.value());
    details.put("result", verdict.resultingValue());
    details.put("verdict", verdict.kind().code());
    details.put("source", proposal.source().code());
    if (!verdict.reasons().isEmpty()) {
      details.put(
          "reasons", String.join(",", verdict.reasons().stream().map(Violation::code).toList()));
    }
    audit.record(
        action,
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        details);
    return new Outcome(
        verdict.kind().code(),
        verdict.resultingValue(),
        raised,
        verdict.reasons().stream().map(Violation::asMap).toList(),
        rowVersion);
  }

  /** Sets the approval dimension when an N/A approval is requested or decided (Core-written). */
  @Transactional(propagation = Propagation.MANDATORY)
  public long approval(
      VersionContext version,
      String requirementId,
      long rowVersion,
      String value,
      Proposal cause,
      UUID reviewId) {
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (current.rowVersion() != rowVersion) {
      throw preconditionFailed();
    }
    if (value.equals(current.approval())) {
      return current.rowVersion();
    }
    return store.apply(
        new Write(
            version.versionId(),
            requirementId,
            Dimension.APPROVAL.column(),
            current.rowVersion(),
            value,
            value,
            "allowed",
            Source.CORE.code(),
            cause.author(),
            null,
            reviewId,
            List.of(),
            "[]",
            null));
  }

  /**
   * Per-requirement human acceptance or rejection of a conclusion (FR-VAL-06) with SoD (G15).
   * Rejection clears any acceptance and returns the finding to assessment in progress.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome accept(
      VersionContext version,
      String requirementId,
      boolean accept,
      String comment,
      long expectedRowVersion,
      UUID actor,
      Map<String, String> stepUpEvidence) {
    if (!accept) {
      Reasons.require(comment);
    }
    if (store.lockVersionShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // Every transition re-verifies the pinned pack version (cached; ADR-0033 amendment 2): a
    // version
    // that fails, for example after its key was removed from the trust store, stops all changes.
    catalogue.version(version.packVersionId());
    // An answer that this person records at the same moment is seen by the check below.
    store.lockRow(version.versionId(), requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (expectedRowVersion != current.rowVersion()) {
      throw preconditionFailed();
    }
    if (!CONCLUSIVE.contains(current.finding())) {
      throw ApiException.conflict(
          "NOT_CONCLUDED", "Only a concluded finding can be accepted or rejected");
    }
    if (accept) {
      requireChangeConfirmed(version.versionId(), requirementId);
    }
    Optional<Violation> vocabularyViolation = G13RestrictedVocabulary.check(comment, vocabulary);
    if (vocabularyViolation.isPresent()) {
      throw reject(
          "acceptRequirementConclusion",
          version,
          requirementId,
          List.of(vocabularyViolation.get()));
    }
    Optional<Violation> sod =
        G15SegregationOfDuties.check(
            actor,
            store.proposalAuthors(version.versionId(), requirementId, CONCLUSION_DIMENSIONS, false),
            verifications.runInitiators(version.versionId(), requirementId),
            evidence
                .basis(version.versionId(), requirementId)
                .map(EvidenceBasis::contributors)
                .orElse(Set.of()));
    if (sod.isPresent()) {
      audit.recordIndependently(
          "acceptRequirementConclusion",
          AuditOutcome.DENIED,
          "assessment_version",
          version.versionId().toString(),
          Map.of("requirementId", requirementId, "reason", sod.get().code()));
      throw ApiException.forbidden(sod.get().code(), sod.get().message());
    }
    Map<String, String> details = new HashMap<>(stepUpEvidence);
    details.put("requirementId", requirementId);
    details.put("decision", accept ? "accept" : "reject");
    details.put("finding", current.finding());
    long rowVersion =
        store.recordAcceptance(
            version.versionId(), requirementId, current.rowVersion(), actor, accept, "[]");
    String resulting = current.finding();
    if (!accept) {
      Outcome reopened =
          propose(
              "acceptRequirementConclusion",
              version,
              requirementId,
              new Proposal(
                  Dimension.FINDING,
                  "assessment_in_progress",
                  comment,
                  List.of(),
                  Source.HUMAN,
                  actor,
                  List.of(),
                  false),
              rowVersion,
              null);
      rowVersion = reopened.rowVersion();
      resulting = reopened.resultingValue();
    }
    audit.record(
        "acceptRequirementConclusion",
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        details);
    outbox.append(
        "requirement.status_changed",
        "requirement_status",
        version.versionId() + "/" + requirementId,
        List.of(version.assessmentId().toString()));
    return new Outcome("allowed", resulting, null, List.of(), rowVersion);
  }

  /**
   * The question whether a decision still holds after a change is settled only when a person
   * decides the same thing anew, or when that decision no longer stands. Approving what was asked
   * before the change, or deciding something else about the requirement, leaves it open.
   */
  private void settleChangeQuestion(
      VersionContext version, CurrentStatus current, Proposal proposal, String result) {
    String requirementId = current.requirementId();
    Dimension dimension = proposal.dimension();
    String about =
        reviews
            .liveTask(version.versionId(), ReviewKind.CHANGE_CONFIRMATION, requirementId)
            .map(t -> t.payload().path("dimension").asString())
            .orElse(null);
    if (about == null) {
      return;
    }
    boolean settled =
        about.equals(dimension.column())
            ? proposal.source() != Source.REVIEW || !StatusStore.stands(about, result)
            : Dimension.FINDING.column().equals(about)
                && (reopensSatisfiedFinding(current, dimension, result)
                    || dimension == Dimension.APPLICABILITY && "not_applicable".equals(result));
    if (settled) {
      reviews.cancel(version.versionId(), ReviewKind.CHANGE_CONFIRMATION, requirementId);
    }
  }

  /** No acceptance while it is open whether the conclusion survives a change, or after a "no". */
  private void requireChangeConfirmed(UUID versionId, String requirementId) {
    boolean open =
        reviews.liveTask(versionId, ReviewKind.CHANGE_CONFIRMATION, requirementId).isPresent();
    boolean refused =
        reviews.latestDecisions(versionId, ReviewKind.CHANGE_CONFIRMATION).stream()
            .filter(d -> d.subjectRef().equals(requirementId) && "reject".equals(d.decision()))
            .anyMatch(d ->
                store.decided(versionId).stream()
                    .anyMatch(s ->
                        s.requirementId().equals(requirementId) && !s.decidedAfter(d.decidedAt())));
    if (open || refused) {
      throw ApiException.conflict(
          "CHANGE_NOT_CONFIRMED",
          open
              ? "A second person has to confirm first that this still holds after a change"
              : "A second person said that this no longer holds after a change. Conclude again");
    }
  }

  /** Users who may not accept or approve this requirement's conclusion (G15). */
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> conflicted(UUID versionId, String requirementId, String dimension) {
    return conflicted(versionId, requirementId, dimension, false);
  }

  /** As above; {@code confirms}: for the confirmation of a critical result by a second person. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> conflicted(
      UUID versionId, String requirementId, String dimension, boolean confirms) {
    Set<UUID> users =
        new java.util.HashSet<>(
            store.proposalAuthors(
                versionId,
                requirementId,
                Dimension.FINDING.column().equals(dimension)
                    ? CONCLUSION_DIMENSIONS
                    : List.of(dimension),
                confirms));
    users.addAll(verifications.runInitiators(versionId, requirementId));
    evidence.basis(versionId, requirementId).ifPresent(b -> users.addAll(b.contributors()));
    if (Dimension.APPLICABILITY.column().equals(dimension)) {
      users.addAll(customer.environmentDeclarants(versionId));
    }
    if (Dimension.REMEDIATION.column().equals(dimension)) {
      users.addAll(closures.involved(versionId, requirementId));
    }
    return users;
  }

  /**
   * An AI proposal never overrides people (security review 1.6a M1): it is refused (409
   * STATUS_HUMAN_OWNED, audited) while a review task on the requirement is live, when the
   * requirement's conclusion was accepted by a person, when a person or a review decision set the
   * dimension's current value, or when it would reopen a Satisfied finding. AI proposals therefore
   * never cancel or replace review tasks.
   */
  private void requireAiMayPropose(
      String action, VersionContext version, CurrentStatus current, Proposal proposal) {
    String requirementId = current.requirementId();
    String reason = null;
    for (ReviewTasks.LiveTask task : reviews.live(version.versionId())) {
      if (task.subjectRef().equals(requirementId) && REQUIREMENT_REVIEWS.contains(task.kind())) {
        reason = "live_review";
        break;
      }
    }
    StatusStore.Ownership ownership =
        store.ownership(version.versionId(), requirementId, proposal.dimension().column());
    if (reason == null && ownership.accepted()) {
      reason = "accepted_conclusion";
    }
    if (reason == null && HUMAN_SOURCES.contains(ownership.source())) {
      reason = "human_value";
    }
    if (reason == null
        && reopensSatisfiedFinding(current, proposal.dimension(), proposal.value())) {
      reason = "reopens_satisfied";
    }
    if (reason != null) {
      audit.recordIndependently(
          action,
          AuditOutcome.DENIED,
          "assessment_version",
          version.versionId().toString(),
          Map.of(
              "requirementId",
              requirementId,
              "dimension",
              proposal.dimension().column(),
              "reason",
              "status_human_owned:" + reason));
      throw ApiException.conflict(
          "STATUS_HUMAN_OWNED", "A person's decision or review on this requirement is in force");
    }
  }

  /**
   * The AI explains a result, it does not choose it: its value must follow from the pack's
   * applicability rules on facts that people confirmed. As long as a rule has no result, the
   * requirement stays undetermined. Not applicable still needs approval (G7).
   */
  private void requireRuleResult(
      String action,
      VersionContext version,
      String requirementId,
      String value,
      List<UUID> evaluationIds) {
    ObjectNode environment = customer.environment(version.versionId());
    if (!follows(value, applicability(version, requirementId, environment, evaluationIds))) {
      throw reject(action, version, requirementId, List.of(NOT_FROM_RULES));
    }
  }

  /** The results of the applicability rules on confirmed facts; recorded if a list is given. */
  private Set<String> applicability(
      VersionContext version,
      String requirementId,
      ObjectNode environment,
      List<UUID> evaluationIds) {
    ObjectNode facts = json.createObjectNode();
    facts.set("environment", environment);
    Set<String> results = new java.util.HashSet<>();
    for (PackCatalogue.Rule rule :
        catalogue.rules(version.packVersionId(), requirementId, "applicability")) {
      if (evaluationIds == null) {
        results.add(
            evaluations.preview(rule.ruleVersionId(), version.rulesRuntime(), facts).asExpected());
      } else {
        RuleEvaluations.Evaluation evaluation =
            evaluations.evaluate(rule.ruleVersionId(), version.rulesRuntime(), facts);
        evaluationIds.add(evaluation.evaluationId());
        results.add(evaluation.result().asExpected());
      }
    }
    return results;
  }

  private static boolean follows(String value, Set<String> results) {
    return switch (value) {
      case "applicable", "conditionally_applicable" -> results.equals(Set.of(value));
      case "not_applicable" -> !results.isEmpty() && NOT_APPLIED.containsAll(results);
      case "undetermined" -> !results.equals(Set.of("applicable"));
      // Set only by the guardrail (G7), which refuses it.
      default -> true;
    };
  }

  /** Whether the rules still leave room for "not applicable" on the facts confirmed by now. */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean mayBeNotApplicable(VersionContext version, String requirementId) {
    return follows(
        "not_applicable",
        applicability(version, requirementId, customer.environment(version.versionId()), null));
  }

  /** Whether the rules say, on the facts confirmed by now, that the requirement applies. */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean applies(VersionContext version, String requirementId) {
    Set<String> results =
        applicability(version, requirementId, customer.environment(version.versionId()), null);
    return !results.isEmpty() && RESOLVED_APPLICABILITY.containsAll(results);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<String> withoutBasis(VersionContext version) {
    List<String> proposed = store.notApplicableByAi(version.versionId());
    if (proposed.isEmpty()) {
      return List.of();
    }
    ObjectNode environment = customer.environment(version.versionId());
    return proposed.stream()
        .filter(r -> !follows("not_applicable", applicability(version, r, environment, null)))
        .toList();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, String> scopeOf(VersionContext version, Collection<String> components) {
    Map<String, String> results = new LinkedHashMap<>();
    if (components.isEmpty()) {
      return results;
    }
    List<PackCatalogue.Rule> rules = catalogue.rulesOfType(version.packVersionId(), "scope");
    ObjectNode environment = customer.environment(version.versionId());
    Map<String, ObjectNode> known = customer.components(version.versionId());
    for (String component : components) {
      ObjectNode facts = json.createObjectNode();
      facts.set("component", known.getOrDefault(component, json.createObjectNode()));
      facts.set("environment", environment);
      Set<String> said = new java.util.HashSet<>();
      for (PackCatalogue.Rule rule : rules) {
        said.add(
            evaluations.preview(rule.ruleVersionId(), version.rulesRuntime(), facts).asExpected());
      }
      results.put(
          component,
          said.contains("in_scope")
              ? "in_scope"
              : !said.isEmpty() && NOT_IN_SCOPE.containsAll(said) ? "investigate" : "undetermined");
    }
    return results;
  }

  /** True when writing {@code to} would leave a Satisfied finding without its basis. */
  static boolean reopensSatisfiedFinding(CurrentStatus current, Dimension dimension, String to) {
    if (!"satisfied".equals(current.finding())) {
      return false;
    }
    return switch (dimension) {
      case EVIDENCE_VALIDATION -> !"sufficient".equals(to);
      case APPLICABILITY -> !RESOLVED_APPLICABILITY.contains(to);
      case TESTING -> "blocked".equals(to);
      default -> false;
    };
  }

  /** Applies a write; a database backstop refusal is audited as DENIED (review M1). */
  private long write(String action, VersionContext version, Write w) {
    try {
      return store.apply(w);
    } catch (ApiException e) {
      if (StatusStore.CONSTRAINT_REFUSED.equals(e.code())) {
        audit.recordIndependently(
            action,
            AuditOutcome.DENIED,
            "assessment_version",
            version.versionId().toString(),
            Map.of(
                "requirementId", w.requirementId(),
                "dimension", w.dimension(),
                "reason", StatusStore.CONSTRAINT_REFUSED));
      }
      throw e;
    }
  }

  private static boolean claimsSufficiency(Proposal proposal) {
    return proposal.is(Dimension.FINDING, "satisfied")
        || proposal.is(Dimension.EVIDENCE_VALIDATION, "sufficient");
  }

  private static boolean closes(Proposal proposal) {
    return proposal.is(Dimension.REMEDIATION, "closed");
  }

  /**
   * Whether every test the requirement needs was done again since the measure opened, with its
   * result among the proof (FR-GAP-03). Always so where the pack has no test for it.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean testedAgain(VersionContext version, String requirementId) {
    return closures
        .reported(version.versionId(), requirementId)
        .filter(r ->
            retests(version, requirementId, r.openedAt(), r.reportedAt()).stream()
                .allMatch(t -> t.shownBy(r.evidenceIds())))
        .isPresent();
  }

  /** The tests that have to be done again after a repair: those the requirement needs. */
  private List<TestRecords.Retest> retests(
      VersionContext version, String requirementId, OffsetDateTime since, OffsetDateTime until) {
    boolean needed =
        store
            .read(version.versionId(), requirementId)
            .filter(s -> !"not_required".equals(s.testing()))
            .isPresent();
    return needed ? tests.retests(version, requirementId, since, until) : List.of();
  }

  /**
   * Whether the reported proof shows the fix (G11): only answers about evidence that was handed in
   * after the measure opened, and is not from an earlier day, count; and with them every
   * sufficiency rule of the requirement holds. What is not named as proof, but is just as new and
   * says the opposite, still contradicts.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean proofSuffices(VersionContext version, String requirementId) {
    Optional<ClosureEvidence.Report> report = closures.reported(version.versionId(), requirementId);
    Optional<EvidenceBasis> basis = evidence.basis(version.versionId(), requirementId);
    if (report.isEmpty() || basis.isEmpty()) {
      return false;
    }
    List<EvidenceFacts.Reading> later =
        since(report.get().openedAt(), report.get().failedProof(), basis.get().readings());
    List<PackCatalogue.Rule> rules =
        catalogue.rules(version.packVersionId(), requirementId, "evidence_sufficiency");
    // All proof that was named must have been read, not only the file that helps.
    return testedAgain(version, requirementId)
        && later.stream()
            .map(EvidenceFacts.Reading::evidenceId)
            .collect(java.util.stream.Collectors.toSet())
            .containsAll(report.get().evidenceIds())
        && !later.isEmpty()
        && !rules.isEmpty()
        && sufficient(version, rules, basis.get().withReadings(later), report.get().evidenceIds());
  }

  /** What was recorded about evidence handed in after the moment and not older than it. */
  private static List<EvidenceFacts.Reading> since(
      OffsetDateTime moment, Set<UUID> without, List<EvidenceFacts.Reading> readings) {
    // The day before in UTC can still be the same day where the person is.
    LocalDate firstDay = moment.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate().minusDays(1);
    return readings.stream()
        .filter(r -> r.receivedAt().isAfter(moment) && !r.evidenceDate().isBefore(firstDay))
        .filter(r -> !without.contains(r.evidenceId()))
        .toList();
  }

  /**
   * The evidence that counts for a conclusion. After an accepted repair the answers about earlier
   * evidence describe the state before it; otherwise they would contradict the proof forever.
   */
  private Optional<EvidenceBasis> counting(UUID versionId, String requirementId) {
    Optional<EvidenceBasis> basis = evidence.basis(versionId, requirementId);
    Optional<ClosureEvidence.Repair> repair = closures.repair(versionId, requirementId);
    return repair.isEmpty()
        ? basis
        : basis.map(b ->
            b.withReadings(since(repair.get().since(), repair.get().failedProof(), b.readings())));
  }

  /** Whether a repair was accepted on proof that still stands. */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean repaired(UUID versionId, String requirementId) {
    return closures.repair(versionId, requirementId).isPresent();
  }

  private Map<String, Integer> validityDays(VersionContext version) {
    Map<String, Integer> days = new HashMap<>();
    for (PackCatalogue.EvidenceDefinition d :
        catalogue.evidenceDefinitions(version.packVersionId())) {
      if (d.factKey() != null) {
        days.put(d.factKey(), d.validityDays());
      }
    }
    return days;
  }

  /**
   * Whether the recorded answers still meet the pack's sufficiency rules today. Time passes between
   * a finding and the completion, and evidence grows too old without any change.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean stillSufficient(VersionContext version, String requirementId) {
    Optional<EvidenceBasis> basis = counting(version.versionId(), requirementId);
    if (basis.isEmpty()) {
      return false;
    }
    return sufficient(
        version,
        catalogue.rules(version.packVersionId(), requirementId, "evidence_sufficiency"),
        basis.get(),
        basis.get().evidenceIds());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Preview> preview(VersionContext version, String requirementId, Set<String> types) {
    Optional<EvidenceBasis> basis = counting(version.versionId(), requirementId);
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    List<Preview> previews = new ArrayList<>();
    for (PackCatalogue.Rule rule : catalogue.rules(version.packVersionId(), requirementId)) {
      if (!types.isEmpty() && !types.contains(rule.ruleType())) {
        continue;
      }
      JsonNode answers = basis.map(EvidenceBasis::facts).orElseGet(json::createObjectNode);
      Optional<Violation> shortfall = Optional.empty();
      if (basis.isPresent() && "evidence_sufficiency".equals(rule.ruleType())) {
        RuleAnswers usable =
            RuleAnswers.select(
                json,
                basis.get(),
                rule.definition(),
                validityDays(version),
                basis.get().evidenceIds(),
                today);
        answers = usable.facts();
        shortfall = usable.shortfall();
      }
      ObjectNode facts = json.createObjectNode();
      facts.set("evidence", answers);
      if ("applicability".equals(rule.ruleType())) {
        facts.set("environment", customer.environment(version.versionId()));
      }
      previews.add(
          new Preview(
              rule.ruleId(),
              rule.ruleVersion(),
              rule.ruleType(),
              shortfall.isPresent()
                  ? "not_evaluable"
                  : evaluations
                      .preview(rule.ruleVersionId(), version.rulesRuntime(), facts)
                      .asExpected(),
              shortfall.map(Violation::message).orElse(null)));
    }
    return previews;
  }

  private boolean sufficient(
      VersionContext version,
      List<PackCatalogue.Rule> rules,
      EvidenceBasis basis,
      Set<UUID> cited) {
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    for (PackCatalogue.Rule rule : rules) {
      RuleAnswers answers =
          RuleAnswers.select(json, basis, rule.definition(), validityDays(version), cited, today);
      ObjectNode facts = json.createObjectNode();
      facts.set("evidence", answers.facts());
      if (answers.shortfall().isPresent()
          || !"sufficient"
              .equals(
                  evaluations
                      .preview(rule.ruleVersionId(), version.rulesRuntime(), facts)
                      .outcome())) {
        return false;
      }
    }
    return true;
  }

  private GuardContext context(
      VersionContext version,
      CurrentStatus current,
      Proposal proposal,
      List<UUID> evaluationIds,
      UUID reviewId) {
    Optional<EvidenceBasis> basis = counting(version.versionId(), current.requirementId());
    List<RuleOutcome> rules = new ArrayList<>();
    if (claimsSufficiency(proposal)) {
      for (PackCatalogue.Rule rule :
          catalogue.rules(
              version.packVersionId(), current.requirementId(), "evidence_sufficiency")) {
        JsonNode bar = rule.definition().path("sufficiency");
        List<String> procedures = new ArrayList<>();
        bar.path("requiredProcedureTypes").forEach(n -> procedures.add(n.asString()));
        String minTrust =
            bar.path("minTrustLevel").isString() ? bar.path("minTrustLevel").asString() : null;
        if (basis.isEmpty()) {
          rules.add(new RuleOutcome(rule.ruleId(), null, null, minTrust, procedures));
          continue;
        }
        RuleAnswers answers =
            RuleAnswers.select(
                json,
                basis.get(),
                rule.definition(),
                validityDays(version),
                proposal.evidenceIds(),
                LocalDate.now(clock.withZone(ZoneOffset.UTC)));
        ObjectNode facts = json.createObjectNode();
        facts.set("evidence", answers.facts());
        RuleEvaluations.Evaluation evaluation =
            evaluations.evaluate(rule.ruleVersionId(), version.rulesRuntime(), facts);
        evaluationIds.add(evaluation.evaluationId());
        rules.add(
            new RuleOutcome(
                rule.ruleId(),
                evaluation.evaluationId(),
                evaluation.result().outcome(),
                minTrust,
                procedures,
                answers.shortfall().orElse(null)));
      }
    }
    List<String> unresolved = new ArrayList<>();
    for (String citation : proposal.citations()) {
      if (!catalogue.requirementExists(version.packVersionId(), citation)) {
        unresolved.add(citation);
      }
    }
    return new GuardContext(
        current,
        proposal,
        basis,
        rules,
        store.confirmation(version.versionId(), current.requirementId(), reviewId),
        tests.requiredTestBlocked(version.versionId(), current.requirementId()),
        tests.blockedTest(version.versionId(), current.requirementId()),
        closes(proposal) && proofSuffices(version, current.requirementId()),
        unresolved,
        vocabulary);
  }

  private ApiException reject(
      String action, VersionContext version, String requirementId, List<Violation> violations) {
    audit.recordIndependently(
        action,
        AuditOutcome.DENIED,
        "assessment_version",
        version.versionId().toString(),
        Map.of(
            "requirementId",
            requirementId,
            "reasons",
            String.join(",", violations.stream().map(Violation::code).toList())));
    return ApiException.rejected(
        "Rejected by compliance guardrails", violations.stream().map(Violation::asMap).toList());
  }

  private String reasonsJson(List<Violation> reasons) {
    return json.writeValueAsString(reasons.stream().map(Violation::asMap).toList());
  }

  static ApiException preconditionFailed() {
    return new ApiException(
        HttpStatus.PRECONDITION_FAILED,
        "PRECONDITION_FAILED",
        "The requirement status has changed");
  }
}
