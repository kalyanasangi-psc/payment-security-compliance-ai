package com.psc.pack.bundle;

import com.psc.pack.crypto.P256;
import com.psc.pack.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** Signs and verifies packs with P-256 keys (ADR-0033 §3 and amendment 4). */
public final class PackSignatures {

  private PackSignatures() {}

  /** Local signer (dev/test stand-in for the signing service). */
  public static PackSigner signer(String keyId, PrivateKey key) {
    return digest ->
        new PackSignature(
            keyId,
            P256.ALGORITHM,
            digest,
            Base64.getEncoder().encodeToString(P256.sign(key, PackSignature.message(digest))));
  }

  /** Verifier over a fixed set of trusted public keys (keyId → key), all P-256. */
  public static PackVerifier verifier(Map<String, PublicKey> trusted) {
    Map<String, PublicKey> keys = Map.copyOf(trusted);
    for (PublicKey key : keys.values()) {
      try {
        P256.requirePublic(key);
      } catch (InvalidKeyException e) {
        throw new IllegalArgumentException("trusted pack keys must be P-256 keys", e);
      }
    }
    return (signature, digest) -> {
      PublicKey key = keys.get(signature.keyId());
      if (key == null
          || !P256.ALGORITHM.equals(signature.algorithm())
          || !MessageDigest.isEqual(
              signature.bundleSha256().getBytes(StandardCharsets.US_ASCII),
              digest.getBytes(StandardCharsets.US_ASCII))) {
        return false;
      }
      try {
        return P256.verify(
            key, PackSignature.message(digest), Base64.getDecoder().decode(signature.signature()));
      } catch (IllegalArgumentException e) {
        return false;
      }
    };
  }

  /**
   * Reads {@code {"keys": [{"keyId", "publicKey"}]}} into a key map. An empty list is valid and
   * trusts nothing: that is how an operator revokes the last key. Anything else that is not such a
   * file is a {@link GeneralSecurityException}.
   */
  public static Map<String, PublicKey> trustedKeys(byte[] json) throws GeneralSecurityException {
    try {
      return readTrustedKeys(Json.parse(json));
    } catch (JacksonException | IllegalArgumentException e) {
      throw new GeneralSecurityException("the trusted keys file is malformed", e);
    }
  }

  private static Map<String, PublicKey> readTrustedKeys(JsonNode root)
      throws GeneralSecurityException {
    if (!root.path("keys").isArray()) {
      throw new GeneralSecurityException("the trusted keys file has no list of keys");
    }
    Map<String, PublicKey> keys = new HashMap<>();
    for (JsonNode k : root.path("keys")) {
      String keyId = k.path("keyId").asString("");
      if (keyId.isBlank()) {
        throw new GeneralSecurityException("trusted key without keyId");
      }
      if (keys.put(keyId, P256.decodePublic(k.path("publicKey").asString(""))) != null) {
        throw new GeneralSecurityException("duplicate trusted keyId " + keyId);
      }
    }
    return keys;
  }
}
