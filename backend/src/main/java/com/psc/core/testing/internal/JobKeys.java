package com.psc.core.testing.internal;

import com.psc.pack.crypto.P256;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Signs what the testing service may do (ADR-0012 §2), with a key of its own (ADR-0028 §3): the
 * service knows only the public part. Without a configured key none is signed outside the local and
 * test profiles, so that no test can run there.
 */
@Component
class JobKeys {

  static final String ISSUER = "psc-authorization";
  static final String AUDIENCE = "psc-worker-manager:local";
  static final String JOB = "psc-test-job+jws";
  static final String WITHDRAWALS = "psc-test-withdrawals+jws";

  private static final Pattern KEY_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
  private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

  private final JsonMapper json;
  private final String keyId;
  private final PrivateKey key;

  JobKeys(
      Environment environment,
      JsonMapper json,
      @Value("${psc.testing.job-key-id:}") String keyId,
      @Value("${psc.testing.job-private-key:}") String privateKey,
      @Value("${psc.testing.job-public-key:}") String publicKey) {
    this.json = json;
    if (keyId.isBlank() && privateKey.isBlank() && publicKey.isBlank()) {
      boolean localOrTest = environment.acceptsProfiles(Profiles.of("local | test"));
      KeyPair pair = localOrTest ? P256.generate() : null;
      this.keyId = "local-" + UUID.randomUUID();
      this.key = pair == null ? null : pair.getPrivate();
      return;
    }
    if (!KEY_ID.matcher(keyId).matches() || privateKey.isBlank() || publicKey.isBlank()) {
      throw new IllegalStateException(
          "psc.testing.job-key-id, job-private-key and job-public-key must be set together");
    }
    try {
      this.key = P256.decodePrivate(privateKey);
      byte[] probe = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
      if (!P256.verify(P256.decodePublic(publicKey), probe, P256.sign(this.key, probe))) {
        throw new IllegalStateException("the psc.testing job keys do not match");
      }
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("the psc.testing job keys are not P-256 keys", e);
    }
    this.keyId = keyId;
  }

  boolean ready() {
    return key != null;
  }

  /** A compact JWS; {@code type} keeps a list of withdrawals from being read as a job. */
  String sign(String type, Map<String, Object> claims) {
    if (key == null) {
      throw new IllegalStateException("no key for security tests");
    }
    String text =
        part(Map.of("alg", P256.ALGORITHM, "kid", keyId, "typ", type)) + "." + part(claims);
    return text
        + "."
        + BASE64.encodeToString(P256.sign(key, text.getBytes(StandardCharsets.US_ASCII)));
  }

  private String part(Map<String, Object> value) {
    return BASE64.encodeToString(json.writeValueAsBytes(value));
  }
}
