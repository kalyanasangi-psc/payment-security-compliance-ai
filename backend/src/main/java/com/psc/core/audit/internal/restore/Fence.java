package com.psc.core.audit.internal.restore;

import java.io.IOException;
import java.util.UUID;

/**
 * Fencing of the old timeline (amendment 2 point 8, steps 3 and 8). Increment B sets the anchor
 * bucket policy's epoch allowlist; locally nothing can be fenced and the result says so.
 */
public interface Fence {

  /** Denies every batch-anchor write; returns the evidence of the change. */
  String fence(UUID restoreId) throws IOException;

  /** Allows anchor writes for {@code epoch} only; returns the evidence of the change. */
  String unfence(UUID restoreId, long epoch) throws IOException;

  /** Local mode: no fence exists, and the record says so. */
  static Fence local() {
    return new Fence() {
      @Override
      public String fence(UUID restoreId) {
        return "not fenced (local anchor directory)";
      }

      @Override
      public String unfence(UUID restoreId, long epoch) {
        return "not fenced (local anchor directory)";
      }
    };
  }
}
