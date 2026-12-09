package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;

/**
 * G4: declaration-only or AI-interpretation-only support (T0/T1) never yields Satisfied; it goes to
 * assessor review (FR-VAL-06).
 */
public final class G04NoDeclarationOnlyBasis implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (!Evidence.claimsSufficiency(p) || c.evidence().isEmpty()) {
      return Optional.empty();
    }
    var basis = c.evidence().get();
    if (basis.declarationOnly() || basis.aiOnly() || Evidence.trust(basis.maxTrustLevel()) <= 1) {
      return Optional.of(
          GuardResult.downgrade(
              p.dimension() == FINDING ? "assessor_review_required" : "insufficient",
              "GUARDRAIL_G4_DECLARATION_ONLY",
              "Declaration-only or AI-only support needs assessor review"));
    }
    return Optional.empty();
  }
}
