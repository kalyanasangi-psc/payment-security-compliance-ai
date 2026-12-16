package com.psc.core.audit.internal.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Approver registry checks and the restore command's mode gate (ADR-0017 amendment 2, A2a). */
class AuditRestoreUnitTest {

  @TempDir Path dir;

  private static String entry(String id, KeyPair keys) {
    return "{\"id\":\""
        + id
        + "\",\"publicKey\":\""
        + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())
        + "\"}";
  }

  private static final UUID RESTORE = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");

  private static byte[] sign(KeyPair keys, String sha) throws Exception {
    return sign(keys, ApproverRegistry.approvalMessage(RESTORE, sha));
  }

  private static byte[] sign(KeyPair keys, byte[] message) throws Exception {
    Signature signer = Signature.getInstance("Ed25519");
    signer.initSign(keys.getPrivate());
    signer.update(message);
    return signer.sign();
  }

  @Test
  void onlyTheRegisteredKeySignsForAnApprover() throws Exception {
    KeyPair alice = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    KeyPair mallory = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    Path file = dir.resolve("registry.json");
    Files.writeString(file, "{\"approvers\":[" + entry("security-lead", alice) + "]}");
    ApproverRegistry registry = ApproverRegistry.load(file);
    String sha = "ab".repeat(32);
    assertThat(registry.verifies("security-lead", RESTORE, sha, sign(alice, sha))).isTrue();
    assertThat(registry.verifies("security-lead", RESTORE, sha, sign(mallory, sha))).isFalse();
    assertThat(registry.verifies("security-lead", RESTORE, "cd".repeat(32), sign(alice, sha)))
        .isFalse();
    assertThat(registry.verifies("nobody", RESTORE, sha, sign(alice, sha))).isFalse();
    // Bound to the purpose and the restore id (review A2a M6).
    assertThat(registry.verifies("security-lead", UUID.randomUUID(), sha, sign(alice, sha)))
        .isFalse();
    assertThat(
            registry.verifies(
                "security-lead",
                RESTORE,
                sha,
                sign(alice, sha.getBytes(StandardCharsets.US_ASCII))))
        .isFalse();
    assertThat(
            new String(ApproverRegistry.approvalMessage(RESTORE, sha), StandardCharsets.US_ASCII))
        .isEqualTo("psc-audit-restore-approval-v1\n" + RESTORE + "\n" + sha);
    assertThat(registry.sha256()).isEqualTo(AuditRestore.sha256Hex(Files.readAllBytes(file)));
  }

  @Test
  void aRegistryWithRepeatedOrInvalidIdsIsRefused() throws Exception {
    KeyPair alice = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    Path repeated = dir.resolve("repeated.json");
    Files.writeString(
        repeated, "{\"approvers\":[" + entry("a", alice) + "," + entry("a", alice) + "]}");
    assertThatThrownBy(() -> ApproverRegistry.load(repeated)).isInstanceOf(IOException.class);
    // One key under two ids would count as two approvers (review A2a M5).
    Path sameKey = dir.resolve("same-key.json");
    Files.writeString(
        sameKey, "{\"approvers\":[" + entry("a", alice) + "," + entry("b", alice) + "]}");
    assertThatThrownBy(() -> ApproverRegistry.load(sameKey)).isInstanceOf(IOException.class);
    Path invalid = dir.resolve("invalid.json");
    Files.writeString(invalid, "{\"approvers\":[" + entry("Not_Valid", alice) + "]}");
    assertThatThrownBy(() -> ApproverRegistry.load(invalid)).isInstanceOf(IOException.class);
  }

  @Test
  void localModeNeedsALocalOrTestCluster() {
    assertThat(AuditRestoreMain.localCluster("test-restored")).isTrue();
    assertThat(AuditRestoreMain.localCluster("local-dev")).isTrue();
    assertThat(AuditRestoreMain.localCluster("prod-eu-1")).isFalse();
    assertThat(AuditRestoreMain.localCluster("")).isFalse();
    assertThat(AuditRestoreMain.localCluster(null)).isFalse();
  }

  @Test
  void theOperatorIdIsValidatedAndNormalised() {
    assertThatThrownBy(
            () -> new AuditRestore(null, null, null, null, null, null, "bad id!", RESTORE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theCommandRunsInLocalModeOnly() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code =
        AuditRestoreMain.run(
            Map.of("PSC_AUDIT_RESTORE_MODE", "aws"),
            new PrintStream(out, true, StandardCharsets.UTF_8));
    assertThat(code).isEqualTo(2);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("increment B");
    assertThat(AuditRestoreMain.run(Map.of(), new PrintStream(new ByteArrayOutputStream())))
        .isEqualTo(2);
  }
}
