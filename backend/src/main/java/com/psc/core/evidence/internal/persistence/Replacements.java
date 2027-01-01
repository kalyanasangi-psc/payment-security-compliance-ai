package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/** Refusals of V48 for records that are corrected by a new one or withdrawn. */
final class Replacements {

  private Replacements() {}

  /** {@code onlyOnce} is the constraint that each record is replaced or withdrawn once. */
  static void guarded(String onlyOnce, Runnable write) {
    try {
      write.run();
    } catch (DuplicateKeyException e) {
      if (String.valueOf(e.getMostSpecificCause().getMessage()).contains(onlyOnce)) {
        throw onlyOnce.equals(FieldworkStore.WITHDRAWN_ONCE) ? alreadyWithdrawn() : replaced();
      }
      throw e;
    } catch (DataAccessException e) {
      throw switch (DatabaseRefusals.reason(e).orElse("")) {
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        // Changed since Core looked, by somebody who did something else at the same time.
        case "fieldwork_replaced" -> replaced();
        case "fieldwork_withdrawn" -> alreadyWithdrawn();
        case "fieldwork_not_author" -> notAuthor();
        case "fieldwork_not_planned" -> notPlanned();
        case "draft_requirement" -> unknownRequirement();
        default -> e;
      };
    }
  }

  static ApiException replaced() {
    return ApiException.conflict("ALREADY_REPLACED", "A newer one took its place already");
  }

  static ApiException alreadyWithdrawn() {
    return ApiException.conflict("ALREADY_WITHDRAWN", "The record was withdrawn already");
  }

  static ApiException notAuthor() {
    return ApiException.forbidden("FORBIDDEN", "Only who recorded it corrects or withdraws it");
  }

  static ApiException notPlanned() {
    return ApiException.rejected(
        "A testing procedure is not in the evidence plan",
        List.of(
            Map.of(
                "code",
                "PROCEDURE_NOT_PLANNED",
                "message",
                "The evidence plan asks for no such testing procedure")));
  }

  static ApiException unknownRequirement() {
    return ApiException.rejected(
        "Unknown requirements",
        List.of(
            Map.of(
                "code",
                "UNKNOWN_REQUIREMENT",
                "message",
                "A requirement is not assessed in this assessment version")));
  }
}
