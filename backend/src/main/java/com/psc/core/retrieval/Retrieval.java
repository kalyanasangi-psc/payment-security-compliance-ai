package com.psc.core.retrieval;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Searches for the caller's tenant and products only; both limits are part of the query itself. */
public interface Retrieval {

  /** A passage of cleaned, untrusted evidence text. */
  record Passage(
      UUID evidenceId, UUID evidenceVersionId, int evidenceVersion, int page, String text) {}

  /** A section of a pack's guidance; {@code ref} is what a citation names. */
  record Guidance(
      String ref,
      String documentTitle,
      String documentVersion,
      String source,
      String heading,
      String text) {}

  /**
   * The best passages of the current evidence of an assessment, for an AI run; only evidence mapped
   * to one of {@code requirementIds} on the assessment version if there are any. Without drafts of
   * the AI (T0).
   */
  List<Passage> passages(
      UUID assessmentId, UUID versionId, Set<String> requirementIds, String query, int limit);

  /**
   * Guidance of a verified pack version: sections about the requirement first, if one is named.
   * Nothing where the pack's licence does not permit its text.
   */
  List<Guidance> guidance(UUID packVersionId, String requirementId, String query, int limit);

  /** The section a citation names, if the pack version has it and may show it. */
  Optional<Guidance> cited(UUID packVersionId, String ref);
}
