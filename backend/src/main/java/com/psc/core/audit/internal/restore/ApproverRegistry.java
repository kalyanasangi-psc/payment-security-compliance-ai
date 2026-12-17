package com.psc.core.audit.internal.restore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Approvers who may sign a restore record (amendment 2 point 10): approver id to Ed25519 public
 * key. Increment B binds KMS keys to people through an IaC registry with a validity period; the
 * local registry is a JSON file {@code {"approvers": [{"id": ..., "publicKey": base64 X.509}]}}.
 */
public final class ApproverRegistry {

  static final String ALGORITHM = "Ed25519";
  private static final Pattern ID = Pattern.compile("^[a-z0-9-]{1,64}$");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Map<String, PublicKey> keys;
  private final String sha256;

  ApproverRegistry(Map<String, PublicKey> keys, String sha256) {
    this.keys = Collections.unmodifiableMap(new HashMap<>(keys));
    this.sha256 = sha256;
  }

  /** Hash of the registry as loaded, recorded in the restore record body (review A2a M4). */
  public String sha256() {
    return sha256;
  }

  /** A registry with no approvers: every restore record's approvals fail. */
  public static ApproverRegistry empty() {
    return new ApproverRegistry(Map.of(), RestoreRecord.sha256Hex(new byte[0]));
  }

  public static ApproverRegistry load(Path file) throws IOException {
    try {
      byte[] bytes = Files.readAllBytes(file);
      JsonNode doc = JSON.readTree(bytes);
      Map<String, PublicKey> keys = new HashMap<>();
      KeyFactory factory = KeyFactory.getInstance(ALGORITHM);
      for (JsonNode entry : doc.required("approvers")) {
        String id = entry.required("id").asString();
        if (!ID.matcher(id).matches() || keys.containsKey(id)) {
          throw new IOException("invalid or repeated approver id");
        }
        byte[] der = Base64.getDecoder().decode(entry.required("publicKey").asString());
        PublicKey key = factory.generatePublic(new X509EncodedKeySpec(der));
        // One key under two ids would count as two approvers (review A2a M5).
        for (PublicKey other : keys.values()) {
          if (java.util.Arrays.equals(other.getEncoded(), key.getEncoded())) {
            throw new IOException("a public key is registered under more than one approver id");
          }
        }
        keys.put(id, key);
      }
      return new ApproverRegistry(keys, AuditRestore.sha256Hex(bytes));
    } catch (JacksonException | GeneralSecurityException | IllegalArgumentException e) {
      throw new IOException("invalid approver registry", e);
    }
  }

  public Optional<PublicKey> key(String approverId) {
    return Optional.ofNullable(keys.get(approverId));
  }

  /**
   * The signed message: a purpose, the restore id and the record body's hash, so a signature made
   * for anything else never counts as an approval (review A2a M6).
   */
  public static byte[] approvalMessage(java.util.UUID restoreId, String recordBodySha256) {
    return ("psc-audit-restore-approval-v1\n" + restoreId + "\n" + recordBodySha256)
        .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  }

  /** Whether {@code signature} is the approver's Ed25519 signature over the approval message. */
  public boolean verifies(
      String approverId, java.util.UUID restoreId, String recordBodySha256, byte[] signature) {
    Optional<PublicKey> key = key(approverId);
    if (key.isEmpty()) {
      return false;
    }
    try {
      Signature verifier = Signature.getInstance(ALGORITHM);
      verifier.initVerify(key.get());
      verifier.update(approvalMessage(restoreId, recordBodySha256));
      return verifier.verify(signature);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }
}
