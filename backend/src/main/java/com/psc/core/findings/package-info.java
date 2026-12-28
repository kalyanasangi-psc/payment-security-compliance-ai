/**
 * Gaps of an assessment and the measures that fix them (FR-GAP-01/02/03, ADR-0025 amendment 3).
 * Gaps are computed from the requirement status and never stored a second time; a measure has a
 * responsible person, a due date, proof and an append-only history. Status changes go through the
 * transition module, which decides whether the proof is enough.
 *
 * <p>Public API: {@link com.psc.core.findings.Remediations} and {@link
 * com.psc.core.findings.GapClass}. Classes under {@code internal} are private.
 */
package com.psc.core.findings;
