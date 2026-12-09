/**
 * Assessments, versions and the lifecycle state machine (ADR-0025 and amendment 1): exact pins,
 * guarded lifecycle transitions with Core-computed exit predicates, scope decisions, completion
 * (G12, gate 20), and new versions and pack migration through human approval (gate 19).
 *
 * <p>This module implements {@link com.psc.core.transition.VersionLookup} for the transition module
 * and {@link com.psc.core.review.ReviewOutcomes} for its review kinds. Classes under {@code
 * internal} are private to the module.
 */
package com.psc.core.assessment;
