/**
 * Guarded requirement status transitions with compliance guardrails G1-G15 (ADR-0025 and amendment
 * 1, LLD section 3). This module is the only writer of requirement status; the database enforces it
 * (status rows change only through the transition functions, which append history).
 *
 * <p>Public API: {@link com.psc.core.transition.RequirementStatuses}, the {@link
 * com.psc.core.transition.Dimension} vocabulary, the {@link com.psc.core.transition.VersionLookup}
 * port (implemented by the assessment module), {@link com.psc.core.transition.CoreTransitions} for
 * Core-sourced writes (evidence collection, G14), and the evidence, verification, test and closure
 * ports (evidence facts are implemented by the evidence module; the others by later increments).
 * Classes under {@code internal} are private.
 */
package com.psc.core.transition;
