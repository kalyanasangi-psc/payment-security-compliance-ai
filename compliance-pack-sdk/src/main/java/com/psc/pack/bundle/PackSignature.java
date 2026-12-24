package com.psc.pack.bundle;

import com.psc.pack.json.Json;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Detached bundle signature ({@code <bundle>.sig}, ADR-0033 §3).
 *
 * @param keyId identifier of the signing key
 * @param algorithm signature algorithm ({@code ES256}, ADR-0033 amendment 4)
 * @param bundleSha256 hex SHA-256 of the canonical bundle bytes
 * @param signature base64 of the 64-byte signature over {@link #message(String)}
 */
public record PackSignature(String keyId, String algorithm, String bundleSha256, String signature) {

  public static final String FORMAT = "psc-pack-signature/1";

  /** Domain-separated message that is signed. */
  public static byte[] message(String bundleSha256) {
    return ("psc-pack-bundle-v1:" + bundleSha256).getBytes(StandardCharsets.US_ASCII);
  }

  public String toJson() {
    ObjectNode node = Json.MAPPER.createObjectNode();
    node.put("format", FORMAT);
    node.put("keyId", keyId);
    node.put("algorithm", algorithm);
    node.put("bundleSha256", bundleSha256);
    node.put("signature", signature);
    return Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
  }

  public static PackSignature fromJson(byte[] bytes) {
    JsonNode node = Json.parse(bytes);
    if (!FORMAT.equals(node.path("format").asString(""))) {
      throw new IllegalArgumentException("not a " + FORMAT + " document");
    }
    return new PackSignature(
        node.path("keyId").asString(""),
        node.path("algorithm").asString(""),
        node.path("bundleSha256").asString(""),
        node.path("signature").asString(""));
  }
}
