package com.psc.core.transition;

import java.util.UUID;

/**
 * Port: what the AI suggested (V30), implemented by the agent-run module. A suggestion counts for
 * nothing. The evidence and findings modules call this inside the transaction in which a person
 * records answers or creates a measure, so the record is the person's, under the rules for people,
 * and the suggestion is marked as taken over together with it.
 */
public interface AiSuggestions {

  /** Refuses (409) unless it is an open suggestion about this evidence version and definition. */
  void takeOverAnswers(
      UUID suggestionId,
      UUID versionId,
      UUID evidenceVersionId,
      String definitionId,
      UUID readingId);

  /** Refuses (409) unless it is an open suggestion for a measure of this requirement. */
  void takeOverMeasure(UUID suggestionId, UUID versionId, String requirementId, UUID remediationId);
}
