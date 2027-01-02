package com.psc.core.evidence;

import java.util.List;
import java.util.UUID;

/** What the evidence plan asks for, for the AI run that looks at it. Changes nothing. */
public interface PlannedEvidence {

  /**
   * One kind of evidence a requirement needs.
   *
   * @param state {@code received}, {@code requested} or {@code needed}
   */
  record Planned(
      String definitionId,
      String evidenceType,
      List<String> targetComponentTypes,
      List<String> methods,
      String state) {

    public Planned {
      targetComponentTypes = List.copyOf(targetComponentTypes);
      methods = List.copyOf(methods);
    }
  }

  /** In the order of the plan, without what is cancelled; each definition once. */
  List<Planned> of(UUID versionId, String requirementId);
}
