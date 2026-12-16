package com.psc.core.audit.internal.merkle;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Format {@code psc-audit-v1} (ADR-0017 amendment 1): salted per-field commitments, leaves, RFC
 * 6962-style Merkle tree and the chained root. Shared by the batcher and the verifier, so both
 * compute exactly the same values. L(x) = 4-byte big-endian length then the UTF-8 bytes; a null
 * value is the length 0xFFFFFFFF with no bytes. Each field has its own salt derived from the row
 * salt, so removing a field's value and its field salt later (tenant deletion) leaves nothing to
 * brute-force while the remaining fields stay verifiable.
 */
public final class AuditMerkle {

  public static final String ALGORITHM = "psc-audit-v1";
  public static final String ZERO = "0".repeat(64);

  private static final byte[] FIELD = "psc-audit-field-v1".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] FIELD_SALT =
      "psc-audit-field-salt-v1".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] CHAIN = "psc-audit-chain-v1".getBytes(StandardCharsets.US_ASCII);
  private static final HexFormat HEX = HexFormat.of();

  private AuditMerkle() {}

  /** Field salt: {@code HMAC-SHA256(key = row salt, "psc-audit-field-salt-v1" ‖ L(name))}. */
  public static byte[] fieldSalt(UUID rowSalt, String name) {
    try {
      javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
      mac.init(new javax.crypto.spec.SecretKeySpec(uuid(rowSalt), "HmacSHA256"));
      mac.update(FIELD_SALT);
      mac.update(lengthPrefixed(name));
      return mac.doFinal();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Commitment to one field: {@code SHA-256("psc-audit-field-v1" ‖ fieldSalt ‖ L(name) ‖
   * L(value))}.
   */
  public static byte[] fieldCommitment(UUID salt, String name, String value) {
    MessageDigest d = sha256();
    d.update(FIELD);
    d.update(fieldSalt(salt, name));
    d.update(lengthPrefixed(name));
    d.update(lengthPrefixed(value));
    return d.digest();
  }

  /**
   * Leaf: {@code SHA-256(0x00 ‖ L(table) ‖ L(rowKey) ‖ commitments in field-name order)}. Field
   * names are ordered by their UTF-8 bytes (ASCII column names), independent of the map's order.
   */
  public static byte[] leaf(String table, String rowKey, UUID salt, Map<String, String> fields) {
    SortedMap<String, String> ordered = new TreeMap<>(fields);
    MessageDigest d = sha256();
    d.update((byte) 0x00);
    d.update(lengthPrefixed(table));
    d.update(lengthPrefixed(rowKey));
    for (Map.Entry<String, String> f : ordered.entrySet()) {
      d.update(fieldCommitment(salt, f.getKey(), f.getValue()));
    }
    return d.digest();
  }

  /** Merkle root over leaves in order: nodes {@code SHA-256(0x01 ‖ l ‖ r)}, odd node promoted. */
  public static byte[] root(List<byte[]> leaves) {
    if (leaves.isEmpty()) {
      return sha256().digest();
    }
    List<byte[]> level = new ArrayList<>(leaves);
    while (level.size() > 1) {
      List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
      for (int i = 0; i < level.size(); i += 2) {
        if (i + 1 < level.size()) {
          MessageDigest d = sha256();
          d.update((byte) 0x01);
          d.update(level.get(i));
          d.update(level.get(i + 1));
          next.add(d.digest());
        } else {
          next.add(level.get(i));
        }
      }
      level = next;
    }
    return level.get(0);
  }

  /**
   * Streaming tree builder with the same result as {@link #root}: merges equal-height subtrees as
   * leaves arrive and folds the remaining stack right to left at the end, so memory stays
   * logarithmic in the number of leaves.
   */
  public static final class Builder {
    private final java.util.ArrayDeque<byte[]> hashes = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Integer> heights = new java.util.ArrayDeque<>();
    private long count;

    public void add(byte[] leaf) {
      byte[] hash = leaf;
      int height = 0;
      while (!heights.isEmpty() && heights.peek() == height) {
        heights.pop();
        hash = node(hashes.pop(), hash);
        height++;
      }
      hashes.push(hash);
      heights.push(height);
      count++;
    }

    public long count() {
      return count;
    }

    public byte[] root() {
      if (hashes.isEmpty()) {
        return sha256().digest();
      }
      java.util.Iterator<byte[]> it = hashes.iterator();
      byte[] acc = it.next();
      while (it.hasNext()) {
        acc = node(it.next(), acc);
      }
      return acc;
    }
  }

  private static byte[] node(byte[] left, byte[] right) {
    MessageDigest d = sha256();
    d.update((byte) 0x01);
    d.update(left);
    d.update(right);
    return d.digest();
  }

  /** Chained root linking a batch to its predecessor (all-zero for the first batch). */
  public static String chained(
      String prevChainedHex,
      String chain,
      long batchNo,
      long fromXid,
      long toXid,
      long leafCount,
      String merkleRootHex) {
    MessageDigest d = sha256();
    d.update(CHAIN);
    d.update(HEX.parseHex(prevChainedHex));
    d.update(lengthPrefixed(chain));
    d.update(
        ByteBuffer.allocate(32)
            .putLong(batchNo)
            .putLong(fromXid)
            .putLong(toXid)
            .putLong(leafCount)
            .array());
    d.update(HEX.parseHex(merkleRootHex));
    return HEX.formatHex(d.digest());
  }

  /**
   * The {@code prev_chained_root} of a chain's first batch in a new epoch (ADR-0017 amendment 2
   * point 15): {@code SHA-256("psc-audit-epoch-v1" ‖ last recovered or surviving chained root (32
   * zero bytes only if the chain never had a batch) ‖ L(chain) ‖ epoch (8-byte big-endian) ‖
   * SHA-256(record body))}.
   */
  public static String epochLink(
      String lastChainedHex, String chain, long epoch, String recordBodySha256Hex) {
    if (epoch < 1) {
      throw new IllegalArgumentException("an epoch link starts epoch 1 or later");
    }
    MessageDigest d = sha256();
    d.update("psc-audit-epoch-v1".getBytes(StandardCharsets.UTF_8));
    d.update(HEX.parseHex(lastChainedHex));
    d.update(lengthPrefixed(chain));
    d.update(ByteBuffer.allocate(8).putLong(epoch).array());
    d.update(HEX.parseHex(recordBodySha256Hex));
    return HEX.formatHex(d.digest());
  }

  public static String hex(byte[] bytes) {
    return HEX.formatHex(bytes);
  }

  static byte[] lengthPrefixed(String value) {
    if (value == null) {
      return new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(4 + bytes.length).putInt(bytes.length).put(bytes).array();
  }

  private static byte[] uuid(UUID value) {
    return ByteBuffer.allocate(16)
        .putLong(value.getMostSignificantBits())
        .putLong(value.getLeastSignificantBits())
        .array();
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
