package com.psc.core.assessment;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * AI-sourced scope decision proposals for the agent-run module (increment 1.6a): the same path as
 * {@code proposeScopeDecision} (lifecycle state, immutability, pack verification, guards G9 and
 * G13, an approval task for every exclusion), recorded with source {@code ai}, the run id and the
 * citations. The proposer is the bound principal (the run's initiator). A live decision by a
 * person, or an accepted one, is never replaced (409 SCOPE_DECISION_HUMAN_OWNED). Only the
 * agent-run module calls this (ArchUnit). The category is Core's choice from the pinned pack, never
 * the caller's; where the pack leaves it open, the proposal is refused (ADR-0033 amendment 6).
 */
public interface ScopeProposals {

  /** Components of a version with a decision in force. */
  Set<String> decided(UUID versionId);

  /** Proposes inside the caller's transaction; returns the {@code ScopeDecision} view. */
  Map<String, Object> propose(
      UUID assessmentId,
      String componentRef,
      String decision,
      String justification,
      UUID agentRunId,
      List<Map<String, String>> citations);
}
