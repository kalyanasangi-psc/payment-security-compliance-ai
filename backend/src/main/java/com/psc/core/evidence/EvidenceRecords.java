package com.psc.core.evidence;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Evidence reads for the agent-run module (increment 1.6a, ADR-0018 amendment): the current
 * version's metadata and provenance ({@code evidence-record.schema.json} fields Core derived), and
 * its cleaned text in pages. Tenant-scoped by RLS; not found unless the record belongs to the given
 * assessment and its product is in the bound scope.
 */
public interface EvidenceRecords {

  /** Those of {@code evidenceIds} that belong to another assessment: a run may not read them. */
  Set<UUID> fromElsewhere(UUID assessmentId, Set<UUID> evidenceIds);

  /** The current version of a record of {@code assessmentId}, without the tenant id. */
  Optional<ObjectNode> currentOf(UUID evidenceId, UUID assessmentId);

  /**
   * Whether a run may not get the content: it was read from a customer's real system and the AI
   * service uses a real model, for which only invented data is approved.
   */
  boolean staysHere(UUID evidenceId);

  /** A page of the cleaned text, without the names of the parts, which may be file names. */
  record TextPage(int evidenceVersion, int page, int pages, String text) {}

  /**
   * A page of the current version's cleaned text, from the file whose checksum was recorded. 404
   * for a page that is not there, 409 for text that cannot be shown.
   */
  TextPage text(UUID evidenceId, UUID assessmentId, int page);

  /**
   * On which page, as a person sees the text, each quote stands word for word; 0 for one that is
   * not there. Spaces and line breaks count as one space.
   */
  List<Integer> locate(UUID evidenceId, UUID assessmentId, List<String> quotes);

  /** Whether a version of the record serves a requirement of this assessment version. */
  boolean maps(UUID evidenceId, UUID versionId);

  /** The id of the current version of a record of the assessment; 404 for anything else. */
  UUID currentVersion(UUID evidenceId, UUID assessmentId);

  /**
   * Checks answers as if a person recorded them, without recording: the current version, mapped to
   * the requirement, answering questions of a definition the pack has for the requirement.
   *
   * @return the evidence version they are about
   */
  UUID checkAnswers(
      UUID evidenceId,
      int evidenceVersion,
      UUID assessmentId,
      String requirementId,
      String definitionId,
      Map<String, JsonNode> answers);
}
