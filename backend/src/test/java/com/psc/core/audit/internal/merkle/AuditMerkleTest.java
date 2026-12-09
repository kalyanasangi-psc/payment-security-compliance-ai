package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Format {@code psc-audit-v1}. Expected values were computed independently (Python hashlib) from
 * the ADR-0017 amendment 1 definitions, not from this implementation.
 */
class AuditMerkleTest {

  private static final UUID SALT = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");

  private static byte[] sha(byte b) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(new byte[] {b});
  }

  private static List<byte[]> leaves(int n) throws Exception {
    List<byte[]> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(sha((byte) i));
    }
    return out;
  }

  @Test
  void rootsMatchIndependentVectors() throws Exception {
    Map<Integer, String> expected =
        Map.of(
            0, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            1, "6e340b9cffb37a989ca544e6bb780a2c78901d3fb33738768511a30617afa01d",
            2, "c71a16f21f917ed84ea2caa90b0904c9179a4c9c2369a9b4ec57e11a3f25a7a2",
            3, "d78663a8f1a2d99ee97fe38a605be2f54e2872c3a63a13077d617e4a940725bd",
            5, "550347fe72bcb7c23a0576eb793f410a6192c5d678b483eb1adfd880720b55ea");
    for (Map.Entry<Integer, String> e : expected.entrySet()) {
      assertThat(AuditMerkle.hex(AuditMerkle.root(leaves(e.getKey()))))
          .as("%d leaves", e.getKey())
          .isEqualTo(e.getValue());
    }
  }

  @Test
  void commitmentsAndLeavesMatchIndependentVectors() {
    assertThat(AuditMerkle.hex(AuditMerkle.fieldCommitment(SALT, "action", "login")))
        .isEqualTo("92b3bf2b1711f7078e6714c3e259db20d78e7c0c77c5eb7c507f0970ae1d5cf4");
    assertThat(AuditMerkle.hex(AuditMerkle.fieldCommitment(SALT, "actor", null)))
        .isEqualTo("18cdbcc552b2d3a5b8490d75fc77e90faf8c3eec60abf4ecb004e7862f03f9f3");
    Map<String, String> fields = new HashMap<>();
    fields.put("seq", "42");
    fields.put("action", "login");
    fields.put("actor", null);
    assertThat(AuditMerkle.hex(AuditMerkle.leaf("audit_event", "42", SALT, fields)))
        .isEqualTo("7b734865bfff0f6a18c083bebb1821997c82531b4c44dec94d3fffb706f4797a");
  }

  @Test
  void chainedRootMatchesIndependentVector() throws Exception {
    String merkle = AuditMerkle.hex(AuditMerkle.root(leaves(3)));
    assertThat(AuditMerkle.chained(AuditMerkle.ZERO, "platform", 1, 0, 100, 3, merkle))
        .isEqualTo("99cf2c8ceda778f02e90a1cb63fbe7527b56d70fa7441f148814d1fc20334808");
  }

  @Test
  void fieldSaltsAreDerivedPerFieldAndMatchIndependentVector() {
    assertThat(AuditMerkle.hex(AuditMerkle.fieldSalt(SALT, "action")))
        .isEqualTo("5dffe1f5aa9d4b377d02211598f37b0b5b08749a1afef5baace1a4a13b31f834");
    assertThat(AuditMerkle.fieldSalt(SALT, "action"))
        .isNotEqualTo(AuditMerkle.fieldSalt(SALT, "outcome"));
  }

  @Test
  void theStreamingBuilderEqualsTheLevelByLevelRoot() throws Exception {
    for (int n = 0; n <= 70; n++) {
      List<byte[]> all = leaves(n);
      AuditMerkle.Builder builder = new AuditMerkle.Builder();
      all.forEach(builder::add);
      assertThat(builder.root()).as("%d leaves", n).isEqualTo(AuditMerkle.root(all));
      assertThat(builder.count()).isEqualTo(n);
    }
  }

  @Test
  void nullEmptyAndSaltAreDistinguished() {
    assertThat(AuditMerkle.fieldCommitment(SALT, "f", null))
        .isNotEqualTo(AuditMerkle.fieldCommitment(SALT, "f", ""));
    assertThat(AuditMerkle.fieldCommitment(SALT, "f", "x"))
        .isNotEqualTo(AuditMerkle.fieldCommitment(UUID.randomUUID(), "f", "x"));
    // Name/value boundaries are length-prefixed: ("ab","c") differs from ("a","bc").
    assertThat(AuditMerkle.fieldCommitment(SALT, "ab", "c"))
        .isNotEqualTo(AuditMerkle.fieldCommitment(SALT, "a", "bc"));
  }

  @Test
  void leafIgnoresInputMapOrderButNotContent() {
    Map<String, String> a = new LinkedHashMap<>();
    a.put("b", "2");
    a.put("a", "1");
    Map<String, String> b = new LinkedHashMap<>();
    b.put("a", "1");
    b.put("b", "2");
    assertThat(AuditMerkle.leaf("t", "1", SALT, a)).isEqualTo(AuditMerkle.leaf("t", "1", SALT, b));
    b.put("b", "3");
    assertThat(AuditMerkle.leaf("t", "1", SALT, a))
        .isNotEqualTo(AuditMerkle.leaf("t", "1", SALT, b));
    assertThat(AuditMerkle.leaf("t", "1", SALT, a))
        .isNotEqualTo(AuditMerkle.leaf("u", "1", SALT, a));
    assertThat(AuditMerkle.leaf("t", "1", SALT, a))
        .isNotEqualTo(AuditMerkle.leaf("t", "2", SALT, a));
  }

  @Test
  void leavesAndNodesAreDomainSeparatedAndOrderMatters() throws Exception {
    List<byte[]> two = leaves(2);
    // A two-leaf root never equals a leaf that hashes the same concatenation.
    MessageDigest d = MessageDigest.getInstance("SHA-256");
    d.update(two.get(0));
    d.update(two.get(1));
    assertThat(AuditMerkle.root(two)).isNotEqualTo(d.digest());
    assertThat(AuditMerkle.root(List.of(two.get(1), two.get(0))))
        .isNotEqualTo(AuditMerkle.root(two));
  }

  @Test
  void chainLinksDependOnEveryInput() throws Exception {
    String merkle = AuditMerkle.hex(AuditMerkle.root(leaves(3)));
    String base = AuditMerkle.chained(AuditMerkle.ZERO, "platform", 1, 0, 100, 3, merkle);
    assertThat(AuditMerkle.chained(base, "platform", 1, 0, 100, 3, merkle)).isNotEqualTo(base);
    assertThat(AuditMerkle.chained(AuditMerkle.ZERO, "platform", 2, 0, 100, 3, merkle))
        .isNotEqualTo(base);
    assertThat(AuditMerkle.chained(AuditMerkle.ZERO, "platform", 1, 1, 100, 3, merkle))
        .isNotEqualTo(base);
    assertThat(AuditMerkle.chained(AuditMerkle.ZERO, "platform", 1, 0, 101, 3, merkle))
        .isNotEqualTo(base);
    assertThat(AuditMerkle.chained(AuditMerkle.ZERO, "platform", 1, 0, 100, 4, merkle))
        .isNotEqualTo(base);
    assertThat(
            AuditMerkle.chained(
                AuditMerkle.ZERO, "tenant:" + UUID.randomUUID(), 1, 0, 100, 3, merkle))
        .isNotEqualTo(base);
  }
}
