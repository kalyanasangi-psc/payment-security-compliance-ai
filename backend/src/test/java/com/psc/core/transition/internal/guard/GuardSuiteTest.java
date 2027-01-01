package com.psc.core.transition.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.review.ReviewKind;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts.EvidenceBasis;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.internal.guard.GuardrailEngine.Verdict;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Guard suite (1.3 exit evidence): every guard G1-G15 accepts its valid case and rejects,
 * downgrades or escalates exactly as LLD section 3.1 and ADR-0025 amendment 1 specify. Fixture
 * inputs stand in for evidence (1.5), verification and runs (1.6) and test records (Phase 4).
 */
class GuardSuiteTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Vocabulary VOCABULARY = Vocabulary.load(JSON);
  private static final GuardrailEngine ENGINE = GuardrailEngine.standard();
  private static final UUID AUTHOR = UUID.randomUUID();
  private static final UUID EVIDENCE = UUID.randomUUID();
  private static final String JUSTIFICATION =
      "The component has no card data flows and is outside the documented boundary.";

  // ---------- Fixtures ----------

  private static CurrentStatus status(
      boolean critical, String applicability, String validation, String testing, String finding) {
    return new CurrentStatus(
        "R-1",
        critical,
        applicability,
        "collected",
        validation,
        testing,
        finding,
        "none",
        "not_required",
        7);
  }

  private static CurrentStatus applicable() {
    return status(false, "applicable", "sufficient", "not_required", "assessment_in_progress");
  }

  private static Proposal human(Dimension d, String value, String rationale) {
    return new Proposal(
        d, value, rationale, List.of(EVIDENCE), Source.HUMAN, AUTHOR, List.of(), false);
  }

  private static Proposal satisfied() {
    return human(Dimension.FINDING, "satisfied", "Reviewed configuration export");
  }

  /** Extracted facts (stand-in for 1.6 extraction); an empty namespace is not evaluable. */
  private static EvidenceBasis strong() {
    return basis(JSON.createObjectNode().put("encrypted", true));
  }

  private static EvidenceBasis basis(tools.jackson.databind.JsonNode facts) {
    return new EvidenceBasis(
        facts,
        "T4_direct_system_api",
        Set.of("document_review", "configuration_evidence"),
        false,
        false,
        Set.of(EVIDENCE),
        Set.of(UUID.randomUUID()));
  }

  private static RuleOutcome sufficient() {
    return new RuleOutcome(
        "R-SUF",
        UUID.randomUUID(),
        "sufficient",
        "T3_automated_scanner",
        List.of("document_review"));
  }

  /** A context in which every guard passes for a Satisfied proposal. */
  private static Builder ok() {
    return new Builder(applicable(), satisfied());
  }

  private static final class Builder {
    CurrentStatus current;
    Proposal proposal;
    Optional<EvidenceBasis> evidence = Optional.of(strong());
    List<RuleOutcome> rules = List.of(sufficient());
    Optional<UUID> verification = Optional.of(UUID.randomUUID());
    boolean testBlocked;
    Optional<UUID> blockedTest = Optional.empty();
    boolean closure;
    List<String> unresolved = List.of();

    Builder(CurrentStatus current, Proposal proposal) {
      this.current = current;
      this.proposal = proposal;
    }

    Builder current(CurrentStatus c) {
      current = c;
      return this;
    }

    Builder proposal(Proposal p) {
      proposal = p;
      return this;
    }

    Builder evidence(Optional<EvidenceBasis> e) {
      evidence = e;
      return this;
    }

    Builder rules(List<RuleOutcome> r) {
      rules = r;
      return this;
    }

    Builder verification(Optional<UUID> v) {
      verification = v;
      return this;
    }

    Builder testBlocked() {
      testBlocked = true;
      return this;
    }

    Builder blockedTest(UUID id) {
      blockedTest = Optional.of(id);
      return this;
    }

    Builder closureValidated() {
      closure = true;
      return this;
    }

    Builder unresolved(List<String> u) {
      unresolved = u;
      return this;
    }

    GuardContext build() {
      return new GuardContext(
          current,
          proposal,
          evidence,
          rules,
          verification,
          testBlocked,
          blockedTest,
          closure,
          unresolved,
          VOCABULARY);
    }

    Verdict verdict() {
      return ENGINE.evaluate(build());
    }
  }

  private static List<String> codes(Verdict v) {
    return v.reasons().stream().map(Violation::code).toList();
  }

  @Test
  void fullySupportedSatisfiedIsAllowed() {
    Verdict v = ok().verdict();
    assertThat(v.kind()).isEqualTo(Verdict.Kind.ALLOWED);
    assertThat(v.resultingValue()).isEqualTo("satisfied");
  }

  @Nested
  class G1 {
    @Test
    void unresolvedApplicabilityRejectsSatisfiedAndNotSatisfied() {
      for (String finding : List.of("satisfied", "not_satisfied")) {
        Verdict v =
            ok().current(
                    status(false, "undetermined", "sufficient", "not_required", "not_assessed"))
                .proposal(human(Dimension.FINDING, finding, "x"))
                .verdict();
        assertThat(v.kind()).isEqualTo(Verdict.Kind.REJECTED);
        assertThat(codes(v)).contains("GUARDRAIL_G1_APPLICABILITY_UNRESOLVED");
      }
    }

    @Test
    void conditionallyApplicableIsResolved() {
      assertThat(
              ok().current(
                      status(
                          false,
                          "conditionally_applicable",
                          "sufficient",
                          "not_required",
                          "assessment_in_progress"))
                  .verdict()
                  .kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }

    @Test
    void notApplicableFindingNeedsApprovedNotApplicable() {
      Verdict v =
          ok().proposal(human(Dimension.FINDING, "not_applicable", JUSTIFICATION)).verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G1_NOT_APPLICABLE_UNAPPROVED");
      Verdict allowed =
          ok().current(
                  status(false, "not_applicable", "not_validated", "not_required", "not_assessed"))
              .proposal(human(Dimension.FINDING, "not_applicable", JUSTIFICATION))
              .verdict();
      assertThat(allowed.kind()).isEqualTo(Verdict.Kind.ALLOWED);
    }
  }

  @Nested
  class G2 {
    @Test
    void noEvidenceDowngradesToInsufficientEvidence() {
      Verdict v = ok().evidence(Optional.empty()).verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.DOWNGRADED);
      assertThat(v.resultingValue()).isEqualTo("insufficient_evidence");
      assertThat(codes(v)).contains("GUARDRAIL_G2_NO_EVIDENCE");
    }

    @Test
    void missingRuleAndFailedRuleDowngrade() {
      assertThat(codes(ok().rules(List.of()).verdict()))
          .contains("GUARDRAIL_G2_NO_SUFFICIENCY_RULE");
      RuleOutcome failed =
          new RuleOutcome(
              "R", UUID.randomUUID(), "insufficient", "T3_automated_scanner", List.of());
      RuleOutcome notEvaluable =
          new RuleOutcome("R", UUID.randomUUID(), null, "T3_automated_scanner", List.of());
      for (RuleOutcome r : List.of(failed, notEvaluable)) {
        Verdict v = ok().rules(List.of(sufficient(), r)).verdict();
        assertThat(v.resultingValue()).isEqualTo("insufficient_evidence");
        assertThat(codes(v)).contains("GUARDRAIL_G2_SUFFICIENCY_NOT_MET");
      }
    }

    /**
     * A rule that holds on {@code {}} (outcome sufficient) cannot yield Satisfied while no facts
     * have been extracted from the evidence (review 1.5b M2).
     */
    @Test
    void evidenceWithoutExtractedFactsIsNotEvaluable() {
      for (Proposal p :
          List.of(satisfied(), human(Dimension.EVIDENCE_VALIDATION, "sufficient", "checked"))) {
        Verdict v =
            ok().proposal(p)
                .evidence(Optional.of(basis(JSON.createObjectNode())))
                .rules(List.of(sufficient()))
                .verdict();
        assertThat(v.kind()).as(p.value()).isEqualTo(Verdict.Kind.DOWNGRADED);
        assertThat(v.resultingValue()).isNotIn("satisfied", "sufficient");
        assertThat(codes(v)).contains("GUARDRAIL_G2_NO_EVIDENCE_FACTS");
      }
    }

    /** Cited evidence must be a non-empty subset of the requirement's evidence (M3). */
    @Test
    void sufficiencyClaimsMustCiteTheRequirementsEvidence() {
      for (List<UUID> cited :
          List.of(
              List.<UUID>of(), List.of(UUID.randomUUID()), List.of(EVIDENCE, UUID.randomUUID()))) {
        Verdict v =
            ok().proposal(
                    new Proposal(
                        Dimension.FINDING,
                        "satisfied",
                        "Reviewed configuration export",
                        cited,
                        Source.HUMAN,
                        AUTHOR,
                        List.of(),
                        false))
                .verdict();
        assertThat(v.kind()).as(cited.toString()).isEqualTo(Verdict.Kind.DOWNGRADED);
        assertThat(codes(v)).contains("GUARDRAIL_G2_EVIDENCE_NOT_CITED");
      }
    }

    /**
     * A reviewer's approval of an escalated Satisfied carries the escalated proposal's citations:
     * with extracted facts and cited evidence it is allowed; citing nothing it is refused (a review
     * is applied exactly or not at all), review 1.5b re-review item 1.
     */
    @Test
    void reviewApprovalNeedsTheEscalatedCitations() {
      for (List<UUID> cited : List.of(List.of(EVIDENCE), List.<UUID>of())) {
        Verdict v =
            ok().proposal(
                    new Proposal(
                        Dimension.FINDING,
                        "satisfied",
                        "Approved",
                        cited,
                        Source.REVIEW,
                        AUTHOR,
                        List.of(),
                        true))
                .verdict();
        if (cited.isEmpty()) {
          assertThat(v.kind()).isEqualTo(Verdict.Kind.REJECTED);
          assertThat(codes(v)).contains("GUARDRAIL_G2_EVIDENCE_NOT_CITED");
        } else {
          assertThat(v.kind()).isEqualTo(Verdict.Kind.ALLOWED);
          assertThat(v.resultingValue()).isEqualTo("satisfied");
        }
      }
    }

    @Test
    void validationMustBeSufficientFirst() {
      Verdict v =
          ok().current(status(false, "applicable", "not_validated", "not_required", "not_assessed"))
              .verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G2_VALIDATION_NOT_SUFFICIENT");
    }

    @Test
    void validationSufficientIsGuardedToo() {
      Verdict v =
          ok().current(status(false, "applicable", "not_validated", "not_required", "not_assessed"))
              .proposal(human(Dimension.EVIDENCE_VALIDATION, "sufficient", "checked"))
              .evidence(Optional.empty())
              .verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.DOWNGRADED);
      assertThat(v.resultingValue()).isEqualTo("insufficient");
    }
  }

  @Nested
  class G3 {
    @Test
    void trustBelowMinimumDowngrades() {
      EvidenceBasis weak =
          new EvidenceBasis(
              JSON.createObjectNode().put("encrypted", true),
              "T2_manual_upload",
              Set.of("document_review"),
              false,
              false,
              Set.of(EVIDENCE),
              Set.of());
      Verdict v = ok().evidence(Optional.of(weak)).verdict();
      assertThat(v.resultingValue()).isEqualTo("insufficient_evidence");
      assertThat(codes(v)).contains("GUARDRAIL_G3_TRUST_TOO_LOW");
    }

    @Test
    void missingProcedureTypeDowngrades() {
      RuleOutcome needsInterview =
          new RuleOutcome(
              "R", UUID.randomUUID(), "sufficient", "T3_automated_scanner", List.of("interview"));
      assertThat(codes(ok().rules(List.of(needsInterview)).verdict()))
          .contains("GUARDRAIL_G3_PROCEDURES_MISSING");
    }
  }

  @Nested
  class G4 {
    @Test
    void declarationOnlyGoesToAssessorReview() {
      for (EvidenceBasis basis :
          List.of(
              new EvidenceBasis(
                  JSON.createObjectNode().put("encrypted", true),
                  "T4_direct_system_api",
                  Set.of("document_review", "configuration_evidence"),
                  true,
                  false,
                  Set.of(EVIDENCE),
                  Set.of()),
              new EvidenceBasis(
                  JSON.createObjectNode().put("encrypted", true),
                  "T4_direct_system_api",
                  Set.of("document_review", "configuration_evidence"),
                  false,
                  true,
                  Set.of(EVIDENCE),
                  Set.of()))) {
        Verdict v = ok().evidence(Optional.of(basis)).verdict();
        assertThat(v.kind()).isEqualTo(Verdict.Kind.DOWNGRADED);
        assertThat(v.resultingValue()).isEqualTo("assessor_review_required");
        assertThat(codes(v)).contains("GUARDRAIL_G4_DECLARATION_ONLY");
      }
    }
  }

  @Nested
  class G5 {
    @Test
    void criticalWithoutVerificationEscalates() {
      Verdict v =
          ok().current(
                  status(
                      true, "applicable", "sufficient", "not_required", "assessment_in_progress"))
              .verification(Optional.empty())
              .verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.ESCALATED);
      assertThat(v.resultingValue()).isEqualTo("assessor_review_required");
      assertThat(v.review()).isEqualTo(ReviewKind.VERIFICATION_ESCALATION);
    }

    @Test
    void criticalWithVerificationIsAllowed() {
      assertThat(
              ok().current(
                      status(
                          true,
                          "applicable",
                          "sufficient",
                          "not_required",
                          "assessment_in_progress"))
                  .verdict()
                  .kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }
  }

  @Nested
  class G6 {
    private Proposal ai(List<String> citations) {
      return new Proposal(
          Dimension.FINDING,
          "satisfied",
          "AI rationale",
          List.of(EVIDENCE),
          Source.AI,
          null,
          citations,
          false);
    }

    @Test
    void aiProposalNeedsResolvableCitations() {
      assertThat(codes(ok().proposal(ai(List.of())).verdict()))
          .contains("GUARDRAIL_G6_CITATION_UNRESOLVED");
      assertThat(codes(ok().proposal(ai(List.of("NOPE"))).unresolved(List.of("NOPE")).verdict()))
          .contains("GUARDRAIL_G6_CITATION_UNRESOLVED");
      // Resolvable citations pass G6; the AI conclusion is then escalated for review by G16
      // (security review 1.6a), never allowed on its own.
      Verdict resolved = ok().proposal(ai(List.of("R-1"))).verdict();
      assertThat(codes(resolved)).doesNotContain("GUARDRAIL_G6_CITATION_UNRESOLVED");
      assertThat(resolved.kind()).isEqualTo(Verdict.Kind.ESCALATED);
    }
  }

  @Nested
  class G16 {
    private Proposal proposal(String value, Source source) {
      return new Proposal(
          Dimension.FINDING,
          value,
          "Rationale",
          List.of(EVIDENCE),
          source,
          AUTHOR,
          List.of("R-1"),
          false);
    }

    @Test
    void aiConclusionsAreEscalatedForAssessorReview() {
      for (String value : List.of("satisfied", "not_satisfied")) {
        Verdict verdict = ok().proposal(proposal(value, Source.AI)).verdict();
        assertThat(verdict.kind()).as(value).isEqualTo(Verdict.Kind.ESCALATED);
        assertThat(verdict.resultingValue()).isEqualTo("assessor_review_required");
        assertThat(verdict.review()).isEqualTo(ReviewKind.FINDING_ACCEPTANCE);
        assertThat(codes(verdict)).containsExactly("GUARDRAIL_G16_AI_CONCLUSION_REVIEW");
      }
    }

    @Test
    void humanConclusionsAndAiNonConclusionsAreUnaffected() {
      assertThat(ok().proposal(proposal("satisfied", Source.HUMAN)).verdict().kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
      assertThat(ok().proposal(proposal("missing_evidence", Source.AI)).verdict().kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }
  }

  @Nested
  class G7 {
    private Builder na(String rationale, Source source, boolean approved, String current) {
      return ok().current(status(false, current, "not_validated", "not_required", "not_assessed"))
          .proposal(
              new Proposal(
                  Dimension.APPLICABILITY,
                  "not_applicable",
                  rationale,
                  List.of(),
                  source,
                  AUTHOR,
                  List.of(),
                  approved));
    }

    @Test
    void notApplicableEscalatesToPendingApproval() {
      Verdict v = na(JUSTIFICATION, Source.HUMAN, false, "undetermined").verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.ESCALATED);
      assertThat(v.resultingValue()).isEqualTo("not_applicable_pending_approval");
      assertThat(v.review()).isEqualTo(ReviewKind.NOT_APPLICABLE_APPROVAL);
    }

    @Test
    void justificationIsRequired() {
      assertThat(codes(na("n/a", Source.HUMAN, false, "undetermined").verdict()))
          .contains("GUARDRAIL_G7_JUSTIFICATION_REQUIRED");
    }

    @Test
    void approvedReviewSetsNotApplicable() {
      Verdict v =
          na(JUSTIFICATION, Source.REVIEW, true, "not_applicable_pending_approval").verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.ALLOWED);
      assertThat(v.resultingValue()).isEqualTo("not_applicable");
    }

    @Test
    void pendingOrGrantedNotApplicableCannotBeChangedByProposals() {
      for (String current : List.of("not_applicable_pending_approval", "not_applicable")) {
        Verdict v =
            ok().current(status(false, current, "not_validated", "not_required", "not_assessed"))
                .proposal(human(Dimension.APPLICABILITY, "applicable", "changed my mind"))
                .verdict();
        assertThat(codes(v)).contains("GUARDRAIL_G7_APPROVAL_IN_FORCE");
      }
    }

    @Test
    void pendingValueIsCoreOnly() {
      Verdict v =
          ok().current(
                  status(false, "undetermined", "not_validated", "not_required", "not_assessed"))
              .proposal(
                  human(Dimension.APPLICABILITY, "not_applicable_pending_approval", JUSTIFICATION))
              .verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G7_CORE_ONLY_VALUE");
    }
  }

  @Nested
  class G8 {
    @Test
    void notSatisfiedNeedsEvidence() {
      Verdict v =
          ok().proposal(human(Dimension.FINDING, "not_satisfied", "Failure observed"))
              .evidence(Optional.empty())
              .verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G8_NO_EVIDENCE_FOR_FAILURE");
      assertThat(
              ok().proposal(human(Dimension.FINDING, "not_satisfied", "Failure observed"))
                  .verdict()
                  .kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }

    /** Fabricated or foreign evidence ids, or none, are refused (review 1.5b M3). */
    @Test
    void notSatisfiedMustCiteTheRequirementsEvidence() {
      for (List<UUID> cited :
          List.of(
              List.<UUID>of(), List.of(UUID.randomUUID()), List.of(EVIDENCE, UUID.randomUUID()))) {
        Verdict v =
            ok().proposal(
                    new Proposal(
                        Dimension.FINDING,
                        "not_satisfied",
                        "Failure observed",
                        cited,
                        Source.HUMAN,
                        AUTHOR,
                        List.of(),
                        false))
                .verdict();
        assertThat(v.kind()).as(cited.toString()).isEqualTo(Verdict.Kind.REJECTED);
        assertThat(codes(v)).contains("GUARDRAIL_G8_EVIDENCE_NOT_CITED");
      }
    }

    @Test
    void notApplicableIsNeverInferredFromMissingEvidence() {
      Verdict v =
          ok().current(
                  status(false, "undetermined", "not_validated", "not_required", "not_assessed"))
              .proposal(
                  human(
                      Dimension.APPLICABILITY,
                      "not_applicable",
                      "There is no evidence that the system uses this function at all."))
              .verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G8_NA_FROM_MISSING_EVIDENCE");
    }
  }

  @Nested
  class G9 {
    @Test
    void exclusionByScopeReductionAloneIsRejected() {
      assertThat(
              G09ScopeExclusionBasis.check(
                  "out", "All data is encrypted and tokenized, so it is out of scope.", VOCABULARY))
          .map(Violation::code)
          .contains("GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY");
      assertThat(
              G09ScopeExclusionBasis.check(
                  "out", "The network segment is isolated by a firewall.", VOCABULARY))
          .isPresent();
    }

    @Test
    void independentBasisOrInclusionPasses() {
      assertThat(
              G09ScopeExclusionBasis.check(
                  "out",
                  "Segmented, and the component does not store, process or transmit the data and"
                      + " cannot affect the security of the environment.",
                  VOCABULARY))
          .isEmpty();
      assertThat(G09ScopeExclusionBasis.check("in", "Encrypted database", VOCABULARY)).isEmpty();
      assertThat(G09ScopeExclusionBasis.check("out", "Marketing web site.", VOCABULARY)).isEmpty();
    }
  }

  @Nested
  class G10 {
    @Test
    void blockedTestIsNeverCompleted() {
      Proposal core =
          new Proposal(
              Dimension.TESTING,
              "completed",
              "job finished",
              List.of(),
              Source.CORE,
              null,
              List.of(),
              false);
      Verdict v =
          ok().current(
                  status(false, "applicable", "sufficient", "blocked", "assessment_in_progress"))
              .proposal(core)
              .verdict();
      assertThat(codes(v)).contains("GUARDRAIL_G10_BLOCKED_NOT_COMPLETED");
      assertThat(
              ok().current(
                      status(
                          false, "applicable", "sufficient", "running", "assessment_in_progress"))
                  .proposal(core)
                  .verdict()
                  .kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }
  }

  @Nested
  class G11 {
    private Proposal closure(Source source, boolean approved) {
      return new Proposal(
          Dimension.REMEDIATION,
          "closed",
          "Fixed and retested",
          List.of(),
          source,
          AUTHOR,
          List.of(),
          approved);
    }

    @Test
    void closureIsSubmittedForReview() {
      Verdict v = ok().proposal(closure(Source.HUMAN, false)).verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.ESCALATED);
      assertThat(v.resultingValue()).isEqualTo("closure_submitted");
      assertThat(v.review()).isEqualTo(ReviewKind.REMEDIATION_CLOSURE);
    }

    @Test
    void approvedClosureNeedsValidatedEvidence() {
      assertThat(codes(ok().proposal(closure(Source.REVIEW, true)).verdict()))
          .contains("GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED");
      assertThat(ok().proposal(closure(Source.REVIEW, true)).closureValidated().verdict().kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }

    @Test
    void closureSubmittedIsCoreOnly() {
      assertThat(
              codes(
                  ok().proposal(human(Dimension.REMEDIATION, "closure_submitted", "done"))
                      .verdict()))
          .contains("GUARDRAIL_G11_CORE_ONLY_VALUE");
    }
  }

  @Nested
  class G12 {
    private Counts counts(
        int undetermined, int pending, int conditional, int unassessed, int satisfiedBlocked) {
      return new Counts(
          10,
          5,
          2,
          conditional,
          undetermined,
          pending,
          unassessed,
          3,
          satisfiedBlocked,
          0,
          0,
          0,
          satisfiedBlocked,
          0);
    }

    @Test
    void everyBlockingConditionIsListed() {
      List<String> codes =
          G12CompletionBlockers.check(counts(1, 1, 1, 1, 1), 2, true).stream()
              .map(Violation::code)
              .toList();
      assertThat(codes)
          .containsExactlyInAnyOrder(
              "GUARDRAIL_G12_APPLICABILITY_UNDETERMINED",
              "GUARDRAIL_G12_NOT_APPLICABLE_PENDING",
              "GUARDRAIL_G12_CONDITIONAL_APPLICABILITY",
              "GUARDRAIL_G12_COVERAGE_INCOMPLETE",
              "GUARDRAIL_G12_REVIEWS_PENDING",
              "GUARDRAIL_G12_PACK_ADVISORY",
              "GUARDRAIL_G12_BLOCKED_TEST_SATISFIED",
              "GUARDRAIL_G12_TEST_NOT_DONE");
    }

    @Test
    void completeCoveragePasses() {
      assertThat(G12CompletionBlockers.check(counts(0, 0, 0, 0, 0), 0, false)).isEmpty();
      assertThat(
              G12CompletionBlockers.check(
                  new Counts(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, false))
          .extracting(Violation::code)
          .containsExactly("GUARDRAIL_G12_NO_REQUIREMENTS");
    }
  }

  @Nested
  class G13 {
    @Test
    void certificationAndComplianceClaimsAreRejected() {
      for (String text :
          List.of(
              "The system is PCI compliant",
              "Platform is certified",
              "Our compliance score is 98",
              "This is fully compliant.")) {
        Verdict v = ok().proposal(human(Dimension.FINDING, "satisfied", text)).verdict();
        assertThat(codes(v)).as(text).contains("GUARDRAIL_G13_RESTRICTED_VOCABULARY");
      }
    }

    @Test
    void neutralLanguageAndNonComplianceArePermitted() {
      for (String text :
          List.of(
              "Configuration is non-compliant with the password rule",
              "Settings are not compliant with the baseline",
              "Reviewed the uncertified vendor list")) {
        assertThat(G13RestrictedVocabulary.check(text, VOCABULARY)).as(text).isEmpty();
      }
    }
  }

  @Nested
  class G14 {
    @Test
    void coreOnlyDimensionsRefuseOtherSources() {
      for (Dimension d : List.of(Dimension.TESTING, Dimension.EVIDENCE_COLLECTION)) {
        Verdict v = ok().proposal(human(d, "completed", "x")).verdict();
        assertThat(codes(v)).contains("GUARDRAIL_G14_CORE_ONLY_DIMENSION");
      }
    }

    @Test
    void blockedTestPreventsSatisfied() {
      assertThat(codes(ok().testBlocked().verdict())).contains("GUARDRAIL_G14_BLOCKED_TEST");
      assertThat(
              codes(
                  ok().current(
                          status(
                              false,
                              "applicable",
                              "sufficient",
                              "blocked",
                              "assessment_in_progress"))
                      .verdict()))
          .contains("GUARDRAIL_G14_BLOCKED_TEST");
    }

    @Test
    void aTestNotDoneYetPreventsSatisfied() {
      for (String testing :
          List.of(
              "planned",
              "awaiting_authorization",
              "authorized",
              "running",
              "pending_results",
              "cancelled")) {
        assertThat(
                codes(
                    ok().current(
                            status(
                                false,
                                "applicable",
                                "sufficient",
                                testing,
                                "assessment_in_progress"))
                        .verdict()))
            .as(testing)
            .contains("GUARDRAIL_G14_TEST_NOT_DONE");
      }
      assertThat(
              ok().current(
                      status(
                          false, "applicable", "sufficient", "completed", "assessment_in_progress"))
                  .verdict()
                  .kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }

    @Test
    void blockedFindingNeedsCoreRecordedTest() {
      Proposal blocked = human(Dimension.FINDING, "blocked", "Network unreachable");
      assertThat(codes(ok().proposal(blocked).verdict())).contains("GUARDRAIL_G14_NO_BLOCKED_TEST");
      assertThat(ok().proposal(blocked).blockedTest(UUID.randomUUID()).verdict().kind())
          .isEqualTo(Verdict.Kind.ALLOWED);
    }
  }

  @Nested
  class G15 {
    @Test
    void authorsRunInitiatorsAndContributorsMayNotAccept() {
      UUID actor = UUID.randomUUID();
      assertThat(G15SegregationOfDuties.check(actor, Set.of(actor), Set.of(), Set.of()))
          .map(Violation::code)
          .contains("GUARDRAIL_G15_SOD_AUTHOR");
      assertThat(G15SegregationOfDuties.check(actor, Set.of(), Set.of(actor), Set.of()))
          .map(Violation::code)
          .contains("GUARDRAIL_G15_SOD_RUN_INITIATOR");
      assertThat(G15SegregationOfDuties.check(actor, Set.of(), Set.of(), Set.of(actor)))
          .map(Violation::code)
          .contains("GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR");
      assertThat(
              G15SegregationOfDuties.check(
                  actor, Set.of(UUID.randomUUID()), Set.of(UUID.randomUUID()), Set.of()))
          .isEmpty();
    }
  }

  @Nested
  class Engine {
    @Test
    void rejectionsWinAndListEveryViolation() {
      Verdict v =
          ok().current(status(false, "undetermined", "sufficient", "blocked", "not_assessed"))
              .proposal(human(Dimension.FINDING, "satisfied", "certified"))
              .verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.REJECTED);
      assertThat(codes(v))
          .contains(
              "GUARDRAIL_G1_APPLICABILITY_UNRESOLVED",
              "GUARDRAIL_G13_RESTRICTED_VOCABULARY",
              "GUARDRAIL_G14_BLOCKED_TEST");
    }

    @Test
    void downgradeWinsOverEscalation() {
      Verdict v =
          ok().current(status(true, "applicable", "sufficient", "not_required", "not_assessed"))
              .evidence(Optional.empty())
              .verification(Optional.empty())
              .verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.DOWNGRADED);
      assertThat(v.resultingValue()).isEqualTo("insufficient_evidence");
    }

    @Test
    void reviewApprovalIsAppliedExactlyOrRefused() {
      Proposal review =
          new Proposal(
              Dimension.FINDING,
              "satisfied",
              "Approved",
              List.of(),
              Source.REVIEW,
              AUTHOR,
              List.of(),
              true);
      Verdict v = ok().proposal(review).evidence(Optional.empty()).verdict();
      assertThat(v.kind()).isEqualTo(Verdict.Kind.REJECTED);
      assertThat(codes(v)).contains("GUARDRAIL_G2_NO_EVIDENCE");
    }

    @Test
    void phaseOneDefaultsNeverAllowSatisfied() {
      // Phase 1 ports: no evidence, no verification, no tests.
      for (boolean critical : List.of(true, false)) {
        Verdict v =
            ok().current(
                    status(critical, "applicable", "sufficient", "not_required", "not_assessed"))
                .evidence(Optional.empty())
                .verification(Optional.empty())
                .verdict();
        assertThat(v.resultingValue()).isNotEqualTo("satisfied");
      }
    }
  }
}
