package com.psc.core.identityaccess.internal.obo;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * The OBO signing key (Ed25519, JDK provider; ADR-0028 §3: its own key, separate from every other
 * token type). In the local and test profiles a key is generated in memory at start-up unless one
 * is configured; elsewhere Core refuses to start without {@code psc.obo.key-id}, {@code
 * psc.obo.private-key} (base64 PKCS#8) and {@code psc.obo.public-key} (base64 X.509), and checks
 * that they form a pair. KMS signing replaces this in increment 1.7.
 */
@Component
class OboKeys {

  static final String ALGORITHM = "Ed25519";

  private static final Logger LOG = LoggerFactory.getLogger(OboKeys.class);
  private static final java.util.regex.Pattern KEY_ID =
      java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

  private final String keyId;
  private final PrivateKey privateKey;
  private final PublicKey publicKey;

  OboKeys(
      Environment environment,
      @Value("${psc.obo.key-id:}") String keyId,
      @Value("${psc.obo.private-key:}") String privateKey,
      @Value("${psc.obo.public-key:}") String publicKey) {
    boolean localOrTest = environment.acceptsProfiles(Profiles.of("local | test"));
    if (keyId.isBlank() && privateKey.isBlank() && publicKey.isBlank()) {
      if (!localOrTest) {
        throw new IllegalStateException(
            "psc.obo.key-id, psc.obo.private-key and psc.obo.public-key are required outside the"
                + " local and test profiles");
      }
      KeyPair pair = generate();
      this.keyId = "local-" + UUID.randomUUID();
      this.privateKey = pair.getPrivate();
      this.publicKey = pair.getPublic();
      LOG.warn("OBO signing key generated in memory (local/test only)");
      return;
    }
    if (keyId.isBlank() || privateKey.isBlank() || publicKey.isBlank()) {
      throw new IllegalStateException(
          "psc.obo.key-id, psc.obo.private-key and psc.obo.public-key must be set together");
    }
    if (!KEY_ID.matcher(keyId).matches()) {
      throw new IllegalStateException("psc.obo.key-id is not a valid key id");
    }
    try {
      KeyFactory factory = KeyFactory.getInstance(ALGORITHM);
      this.privateKey =
          factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey)));
      this.publicKey =
          factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)));
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("psc.obo signing keys are not Ed25519 keys", e);
    }
    this.keyId = keyId;
    if (!pairs(this.privateKey, this.publicKey)) {
      throw new IllegalStateException("psc.obo.private-key and psc.obo.public-key do not match");
    }
  }

  String keyId() {
    return keyId;
  }

  /** The verification key for {@code kid}, if it is the current key. */
  Optional<PublicKey> verificationKey(String kid) {
    return keyId.equals(kid) ? Optional.of(publicKey) : Optional.empty();
  }

  byte[] sign(byte[] input) {
    try {
      Signature signature = Signature.getInstance(ALGORITHM);
      signature.initSign(privateKey);
      signature.update(input);
      return signature.sign();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("OBO signing failed", e);
    }
  }

  static boolean verify(PublicKey key, byte[] input, byte[] signatureBytes) {
    try {
      Signature signature = Signature.getInstance(ALGORITHM);
      signature.initVerify(key);
      signature.update(input);
      return signature.verify(signatureBytes);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static KeyPair generate() {
    try {
      return KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Ed25519 is not available", e);
    }
  }

  private static boolean pairs(PrivateKey privateKey, PublicKey publicKey) {
    byte[] probe = ("psc-obo-key-check-" + UUID.randomUUID()).getBytes(StandardCharsets.US_ASCII);
    try {
      Signature signature = Signature.getInstance(ALGORITHM);
      signature.initSign(privateKey);
      signature.update(probe);
      return verify(publicKey, probe, signature.sign());
    } catch (GeneralSecurityException e) {
      return false;
    }
  }
}
