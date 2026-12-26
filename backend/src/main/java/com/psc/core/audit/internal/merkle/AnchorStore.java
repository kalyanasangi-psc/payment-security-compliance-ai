package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Write-once anchor storage for batch roots (ADR-0017 amendment 1): a local directory for
 * development and tests, or a locked S3 bucket in the log-archive account (amendment 5). Keys are
 * {@code chains/<chain>/<batch_no, 12 digits>.json} in epoch 0 and {@code chains/<chain>/e<epoch, 4
 * digits>/<batch_no, 12 digits>.json} from epoch 1 (ADR-0017 amendment 2); restore records live
 * under {@code restores/<restore id>/}. Implementations report every storage failure as {@link
 * IOException} (an SDK-based adapter wraps its unchecked exceptions), so the batcher can isolate a
 * failing anchor.
 */
public interface AnchorStore {

  /** Outcome of a create-only write. */
  enum Put {
    CREATED,
    EXISTS_SAME,
    EXISTS_DIFFERENT
  }

  /** An object too large to be an anchor or a restore record. */
  final class InvalidObject extends IOException {
    private static final long serialVersionUID = 1L;

    InvalidObject() {
      super("an object in the anchor store is too large");
    }
  }

  /** Writes the anchor if the key is new; never overwrites. */
  Put putIfAbsent(String key, byte[] content) throws IOException;

  Optional<byte[]> get(String key) throws IOException;

  /** Every stored key. */
  List<String> keys() throws IOException;

  /**
   * Whether a key exists ; used by the batcher's restore pre-check. Anything but a definite
   * "absent" must throw, never return false (an S3 adapter treats a 403 as an error).
   */
  default boolean exists(String key) throws IOException {
    return get(key).isPresent();
  }

  /** A stored object that its storage does not protect as it should, with a finding code. */
  record Weakness(String key, String code) {}

  /**
   * Weaknesses of the objects of the last {@link #keys()} listing, for the verifier: an object with
   * more than one version or a delete marker, or a lock weaker than expected. Empty for storage
   * without versions and locks.
   */
  default List<Weakness> weaknesses() throws IOException {
    return List.of();
  }

  /** The epoch-0 key of a batch (amendment 1 form). */
  static String key(String chain, long batchNo) {
    return key(chain, 0, batchNo);
  }

  /** The key of a batch; epoch 0 keeps the amendment 1 form, so {@code e0000/} never exists. */
  static String key(String chain, long epoch, long batchNo) {
    if (epoch < 0 || epoch > 9999 || batchNo < 1) {
      throw new IllegalArgumentException("invalid epoch or batch number");
    }
    return epoch == 0
        ? String.format("chains/%s/%012d.json", chain, batchNo)
        : String.format("chains/%s/e%04d/%012d.json", chain, epoch, batchNo);
  }
}
