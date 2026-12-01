package com.psc.core.transition;

import java.util.UUID;

/**
 * Port: validated remediation-closure evidence (Phase 2). Phase 1 has none, so a remediation
 * closure can be submitted for review (G11) but never approved.
 */
public interface ClosureEvidence {

  boolean validatedClosure(UUID versionId, String requirementId);
}
