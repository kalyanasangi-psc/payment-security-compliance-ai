package com.psc.core.transition;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Public guardrail checks for entry points outside requirement status: scope decisions (G9, G13),
 * free text (G13) and completion (G12). Each returns the violations ({@code code}, {@code
 * message}); empty means the check passed.
 */
public interface Guardrails {

  List<Map<String, String>> scopeDecision(String decision, String justification);

  List<Map<String, String>> freeText(String text);

  /**
   * A list whose entries passed {@link #freeText} one by one, as people read it: a claim or a
   * number can be spread over several entries. Network addresses are no pieces of a number,
   * although together their digits can look like a card number.
   */
  List<Map<String, String>> entries(List<String> entries);

  /** G12 over the version's statuses, its live review tasks and its pinned pack version. */
  List<Map<String, String>> completionBlockers(
      UUID versionId, int liveReviewTasks, boolean packDefective);
}
