/**
 * Core evidence module (increment 1.5b, ADR-0010 rev 3 and amendment 2): upload records that pin
 * tenant, assessment and version server-side; one-time pipeline stage transitions; immutable
 * evidence versions with provenance and requirement mappings; and the {@link
 * com.psc.core.transition.EvidenceFacts} port for the transition guards.
 *
 * <p>Public API: {@link com.psc.core.evidence.EvidenceIntake} (the pipeline-facing intake; the HTTP
 * adapter with service identity arrives in 1.5c) and the {@link com.psc.core.evidence.UploadTarget}
 * storage port. Classes under {@code internal} are private to the module.
 */
package com.psc.core.evidence;
