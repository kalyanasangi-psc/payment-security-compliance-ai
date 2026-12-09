package com.psc.core.evidence;

import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.node.ObjectNode;

/**
 * Evidence record reads for the agent-run module (increment 1.6a, {@code get_evidence}): the
 * current version's metadata and provenance ({@code evidence-record.schema.json} fields Core
 * derived), never evidence content. Tenant-scoped by RLS; empty unless the record belongs to the
 * given assessment and its product is in the bound scope.
 */
public interface EvidenceRecords {

  /** The current version of a record of {@code assessmentId}, without the tenant id. */
  Optional<ObjectNode> currentOf(UUID evidenceId, UUID assessmentId);
}
