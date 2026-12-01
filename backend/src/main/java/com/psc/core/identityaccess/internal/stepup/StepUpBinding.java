package com.psc.core.identityaccess.internal.stepup;

import com.psc.pack.json.CanonicalJson;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a step-up approves: the action, the resource and the request body. The digest is recomputed
 * from the actual request (ADR-0032 §4); the WebAuthn challenge binds the nonce to all of it (§3).
 *
 * @param action OpenAPI x-authz action
 * @param resourceType resource type (for example {@code membership})
 * @param resourceId resource id, or {@code new} for creates
 * @param body request body (or an empty map)
 */
public record StepUpBinding(String action, String resourceType, String resourceId, Object body) {

  static final byte[] DOMAIN = "psc-step-up-v1".getBytes(StandardCharsets.US_ASCII);

  public static StepUpBinding of(String action, String resourceType, String resourceId) {
    return new StepUpBinding(action, resourceType, resourceId, Map.of());
  }

  /** Hex SHA-256 of the canonical JSON of {action, resourceType, resourceId, body}. */
  public String digest(JsonMapper json) {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("action", action);
    value.put("resourceType", resourceType);
    value.put("resourceId", resourceId);
    value.put("body", body);
    return CanonicalJson.sha256Hex(json, value);
  }

  /** WebAuthn challenge = SHA-256(domain ‖ L(nonce) ‖ L(action) ‖ L(type) ‖ L(id) ‖ digest). */
  public static byte[] challenge(
      byte[] nonce, String action, String resourceType, String resourceId, String digestHex) {
    byte[] digest = HexFormat.of().parseHex(digestHex);
    byte[] a = action.getBytes(StandardCharsets.UTF_8);
    byte[] t = resourceType.getBytes(StandardCharsets.UTF_8);
    byte[] i = resourceId.getBytes(StandardCharsets.UTF_8);
    ByteBuffer buffer =
        ByteBuffer.allocate(
            DOMAIN.length + 16 + nonce.length + a.length + t.length + i.length + digest.length);
    buffer.put(DOMAIN);
    for (byte[] part : new byte[][] {nonce, a, t, i}) {
      buffer.putInt(part.length).put(part);
    }
    buffer.put(digest);
    try {
      return java.security.MessageDigest.getInstance("SHA-256").digest(buffer.array());
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
