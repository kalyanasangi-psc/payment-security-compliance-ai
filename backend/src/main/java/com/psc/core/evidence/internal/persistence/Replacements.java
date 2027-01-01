package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.web.ApiException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/** Refusals of V48 for records that are corrected by a new one. */
final class Replacements {

  private Replacements() {}

  /** {@code onlyOnce} is the constraint that each record is replaced once. */
  static void guarded(String onlyOnce, Runnable write) {
    try {
      write.run();
    } catch (DuplicateKeyException e) {
      if (String.valueOf(e.getMostSpecificCause().getMessage()).contains(onlyOnce)) {
        throw ApiException.conflict("ALREADY_REPLACED", "A newer one took its place already");
      }
      throw e;
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter("version_immutable"::equals).isPresent()) {
        throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      }
      throw e;
    }
  }
}
