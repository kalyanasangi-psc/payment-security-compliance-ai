package com.psc.core.assessment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a report says about an assessment version, and what it rests on. Tenant-scoped (RLS);
 * callers check the product.
 */
public interface AssessmentFacts {

  /**
   * @param closedReason completed, superseded or cancelled; null while it is open
   */
  record Facts(
      String name,
      String product,
      String environment,
      String environmentKind,
      String closedReason,
      List<ScopeDecision> scope) {

    public Facts {
      scope = List.copyOf(scope);
    }
  }

  /**
   * A scope decision that counts; {@code approvalState} as in the API contract.
   *
   * @param category the stored identifier, null when it has none
   * @param categoryOfPack false for the five values from before the packs named them
   * @param categoryLabel its words, null when it has none
   */
  record ScopeDecision(
      String componentRef,
      String category,
      boolean categoryOfPack,
      String categoryLabel,
      String decision,
      String justification,
      String approvalState,
      String source) {

    /**
     * What the fingerprint of a report covers. Its form for those five values must never change:
     * stored fingerprints were made with it, and another form would make every earlier report look
     * outdated and refuse its sign-off. The label is not part of it, since it is no result.
     */
    public String fingerprint() {
      return "ScopeDecision[componentRef="
          + componentRef
          + (categoryOfPack ? ", categoryOfPack=" : ", category=")
          + category
          + ", decision="
          + decision
          + ", justification="
          + justification
          + ", approvalState="
          + approvalState
          + ", source="
          + source
          + "]";
    }
  }

  Optional<Facts> facts(UUID versionId);

  /** The confirmed architecture version it rests on; none before its profile is fixed. */
  Optional<UUID> architecture(UUID versionId);
}
