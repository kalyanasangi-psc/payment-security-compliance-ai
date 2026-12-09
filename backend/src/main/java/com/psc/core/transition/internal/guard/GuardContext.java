package com.psc.core.transition.internal.guard;

import com.psc.core.transition.EvidenceFacts.EvidenceBasis;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Everything a guard may look at. Built by the transition service from business state and the
 * fail-closed ports; guards are pure functions of it.
 *
 * @param sufficiencyRules the pack's sufficiency rules for the requirement, evaluated when evidence
 *     facts exist
 * @param unresolvedCitations cited requirement ids that are not in the pinned catalogue (G6)
 */
public record GuardContext(
    CurrentStatus current,
    Proposal proposal,
    Optional<EvidenceBasis> evidence,
    List<RuleOutcome> sufficiencyRules,
    Optional<UUID> verification,
    boolean requiredTestBlocked,
    Optional<UUID> blockedTest,
    boolean closureValidated,
    List<String> unresolvedCitations,
    Vocabulary vocabulary) {

  public GuardContext {
    sufficiencyRules = List.copyOf(sufficiencyRules);
    unresolvedCitations = List.copyOf(unresolvedCitations);
  }
}
