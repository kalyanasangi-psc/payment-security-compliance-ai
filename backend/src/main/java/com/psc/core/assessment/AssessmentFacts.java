package com.psc.core.assessment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What a report says about an assessment version, for the reporting module. Tenant-scoped (RLS);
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
   * @param categoryLabel null when it has no category
   */
  record ScopeDecision(
      String componentRef,
      String categoryLabel,
      String decision,
      String justification,
      String approvalState,
      String source) {}

  Optional<Facts> facts(UUID versionId);
}
