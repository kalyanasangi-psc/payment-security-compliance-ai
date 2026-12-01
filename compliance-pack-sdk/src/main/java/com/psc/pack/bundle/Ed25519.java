package com.psc.pack.bundle;

import com.psc.pack.json.Json;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Ed25519 signer and verifier for Phase 1 (ADR-0033 §3). Keys are base64 PKCS#8 / X.509. */
public final class Ed25519 {

  public static final String ALGORITHM = "Ed25519";

  private Ed25519() {}

  public static KeyPair generate() {
    try {
      return KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String encodePrivate(PrivateKey key) {
    return Base64.getEncoder().encodeToString(key.getEncoded());
  }

  public static String encodePublic(PublicKey key) {
    return Base64.getEncoder().encodeToString(key.getEncoded());
  }

  public static PrivateKey decodePrivate(String base64) throws GeneralSecurityException {
    return KeyFactory.getInstance(ALGORITHM)
        .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
  }

  public static PublicKey decodePublic(String base64) throws GeneralSecurityException {
    return KeyFactory.getInstance(ALGORITHM)
        .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
  }

  /** Local signer (dev/test stand-in for the signing service). */
  public static PackSigner signer(String keyId, PrivateKey key) {
    return digest -> {
      try {
        Signature s = Signature.getInstance(ALGORITHM);
        s.initSign(key);
        s.update(PackSignature.message(digest));
        return new PackSignature(
            keyId, ALGORITHM, digest, Base64.getEncoder().encodeToString(s.sign()));
      } catch (GeneralSecurityException e) {
        throw new IllegalStateException("signing failed", e);
      }
    };
  }

  /** Verifier over a fixed set of trusted public keys (keyId → key). */
  public static PackVerifier verifier(Map<String, PublicKey> trusted) {
    Map<String, PublicKey> keys = Map.copyOf(trusted);
    return (signature, digest) -> {
      PublicKey key = keys.get(signature.keyId());
      if (key == null
          || !ALGORITHM.equals(signature.algorithm())
          || !MessageDigest.isEqual(
              signature.bundleSha256().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
              digest.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
        return false;
      }
      try {
        Signature s = Signature.getInstance(ALGORITHM);
        s.initVerify(key);
        s.update(PackSignature.message(digest));
        return s.verify(Base64.getDecoder().decode(signature.signature()));
      } catch (GeneralSecurityException | IllegalArgumentException e) {
        return false;
      }
    };
  }

  /** Reads {@code {"keys": [{"keyId", "publicKey"}]}} into a key map. */
  public static Map<String, PublicKey> trustedKeys(byte[] json) throws GeneralSecurityException {
    JsonNode root = Json.parse(json);
    Map<String, PublicKey> keys = new HashMap<>();
    for (JsonNode k : root.path("keys")) {
      String keyId = k.path("keyId").asString("");
      if (keyId.isBlank()) {
        throw new GeneralSecurityException("trusted key without keyId");
      }
      if (keys.put(keyId, decodePublic(k.path("publicKey").asString(""))) != null) {
        throw new GeneralSecurityException("duplicate trusted keyId " + keyId);
      }
    }
    return keys;
  }
}
