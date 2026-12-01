package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Write-once anchor storage for batch roots (ADR-0017 amendment 1). Phase 1: a local directory;
 * 1.7: S3 Object Lock (compliance mode) in the log-archive account with {@code If-None-Match: *}.
 * Keys are {@code chains/<chain>/<batch_no, 12 digits>.json}. Implementations report every storage
 * failure as {@link IOException} (an SDK-based adapter wraps its unchecked exceptions), so the
 * batcher can isolate a failing anchor.
 */
public interface AnchorStore {

  /** Outcome of a create-only write. */
  enum Put {
    CREATED,
    EXISTS_SAME,
    EXISTS_DIFFERENT
  }

  /** Writes the anchor if the key is new; never overwrites. */
  Put putIfAbsent(String key, byte[] content) throws IOException;

  Optional<byte[]> get(String key) throws IOException;

  /** Every stored key. */
  List<String> keys() throws IOException;

  static String key(String chain, long batchNo) {
    return String.format("chains/%s/%012d.json", chain, batchNo);
  }
}
