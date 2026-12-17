package com.psc.core.audit.internal.restore;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.audit.internal.merkle.AnchorStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The approval rule the procedure and the verifier share (ADR-0017 amendment 2 point 10). */
class RestoreApprovalsTest {

  private static final UUID RESTORE = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
  private static final String SHA = "ab".repeat(32);

  @TempDir Path dir;

  /** An in-memory anchor store. */
  private static final class Memory implements AnchorStore {
    private final Map<String, byte[]> objects = new TreeMap<>();

    @Override
    public Put putIfAbsent(String key, byte[] content) {
      return objects.putIfAbsent(key, content) == null ? Put.CREATED : Put.EXISTS_SAME;
    }

    @Override
    public Optional<byte[]> get(String key) {
      return Optional.ofNullable(objects.get(key));
    }

    @Override
    public List<String> keys() {
      return new ArrayList<>(objects.keySet());
    }
  }

  private static byte[] sign(KeyPair keys, byte[] message) throws Exception {
    Signature s = Signature.getInstance("Ed25519");
    s.initSign(keys.getPrivate());
    s.update(message);
    return s.sign();
  }

  private static void put(Memory store, String approver, byte[] sig, String name) {
    store.putIfAbsent("restores/" + RESTORE + "/approvals/" + approver + "/" + name + ".sig", sig);
  }

  private static void approve(Memory store, String approver, KeyPair keys) throws Exception {
    byte[] sig = sign(keys, ApproverRegistry.approvalMessage(RESTORE, SHA));
    put(store, approver, sig, RestoreRecord.sha256Hex(sig));
  }

  private ApproverRegistry registry(Map<String, KeyPair> approvers) throws Exception {
    StringBuilder json = new StringBuilder("{\"approvers\":[");
    String sep = "";
    for (var e : approvers.entrySet()) {
      json.append(sep)
          .append("{\"id\":\"")
          .append(e.getKey())
          .append("\",\"publicKey\":\"")
          .append(Base64.getEncoder().encodeToString(e.getValue().getPublic().getEncoded()))
          .append("\"}");
      sep = ",";
    }
    Path file = dir.resolve(UUID.randomUUID() + ".json");
    Files.writeString(file, json.append("]}").toString());
    return ApproverRegistry.load(file);
  }

  @Test
  void onlyDistinctRegistryApproversOtherThanTheOperatorCount() throws Exception {
    KeyPair alice = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    KeyPair bob = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    KeyPair carol = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    ApproverRegistry registry = registry(Map.of("alice", alice, "bob", bob, "carol", carol));
    Memory store = new Memory();
    approve(store, "alice", alice);
    approve(store, "alice", alice); // the same signature again is one approval
    approve(store, "carol", carol); // the operator
    // Bob's signature filed under a name that is not its hash, and one for another purpose.
    byte[] good = sign(bob, ApproverRegistry.approvalMessage(RESTORE, SHA));
    put(store, "bob", good, "00".repeat(32));
    byte[] bare = sign(bob, SHA.getBytes(StandardCharsets.US_ASCII));
    put(store, "bob", bare, RestoreRecord.sha256Hex(bare));
    assertThat(RestoreRecord.approvers(store, registry, RESTORE, SHA, "carol"))
        .containsExactly("alice");
    approve(store, "bob", bob);
    assertThat(RestoreRecord.approvers(store, registry, RESTORE, SHA, "carol"))
        .containsExactly("alice", "bob");
    // Another restore id or body hash is not approved by these signatures.
    assertThat(RestoreRecord.approvers(store, registry, UUID.randomUUID(), SHA, "carol")).isEmpty();
    assertThat(RestoreRecord.approvers(store, registry, RESTORE, "cd".repeat(32), "carol"))
        .isEmpty();
    assertThat(RestoreRecord.approvers(store, ApproverRegistry.empty(), RESTORE, SHA, "carol"))
        .isEmpty();
  }
}
