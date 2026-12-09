package com.psc.core.transition.internal.guard;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * G15: the acceptor or approver is not the proposal author, the run initiator, or an uploader or
 * collector of cited evidence (FR-IAM-05, ADR-0018 rev 3).
 */
public final class G15SegregationOfDuties {

  private G15SegregationOfDuties() {}

  public static Optional<Violation> check(
      UUID actor, Set<UUID> authors, Set<UUID> runInitiators, Set<UUID> contributors) {
    if (authors.contains(actor)) {
      return Optional.of(
          new Violation("GUARDRAIL_G15_SOD_AUTHOR", "The proposal author may not accept it"));
    }
    if (runInitiators.contains(actor)) {
      return Optional.of(
          new Violation("GUARDRAIL_G15_SOD_RUN_INITIATOR", "The run initiator may not accept it"));
    }
    if (contributors.contains(actor)) {
      return Optional.of(
          new Violation(
              "GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR",
              "An uploader or collector of the evidence may not accept it"));
    }
    return Optional.empty();
  }
}
