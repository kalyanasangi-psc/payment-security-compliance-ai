package com.psc.core.testing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.crypto.P256;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

/** The key that signs security tests. */
class JobKeysTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static MockEnvironment profile(String name) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(name);
    return environment;
  }

  @Test
  void theSignatureCoversTypeKeyAndClaims() throws Exception {
    KeyPair pair = P256.generate();
    String publicKey = P256.encodePublic(pair.getPublic());
    JobKeys keys =
        new JobKeys(
            profile("local"), JSON, "job-1", P256.encodePrivate(pair.getPrivate()), publicKey);
    String[] parts = keys.sign(JobKeys.JOB, Map.of("jti", "x")).split("\\.");
    assertThat(parts).hasSize(3);
    var header = JSON.readTree(Base64.getUrlDecoder().decode(parts[0]));
    assertThat(header.toString()).contains("ES256", "job-1", "psc-test-job+jws");
    byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
    byte[] text = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
    assertThat(P256.verify(P256.decodePublic(publicKey), text, signature)).isTrue();
  }

  @Test
  void withoutAKeyNothingIsSignedOutsideLocalAndTest() {
    JobKeys none = new JobKeys(profile("production"), JSON, "", "", "");
    assertThat(none.ready()).isFalse();
    assertThatThrownBy(() -> none.sign(JobKeys.JOB, Map.of()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(new JobKeys(profile("local"), JSON, "", "", "").ready()).isTrue();
  }

  @Test
  void halfAKeyOrTwoThatDoNotMatchStopTheStart() {
    KeyPair one = P256.generate();
    KeyPair two = P256.generate();
    String privateKey = P256.encodePrivate(one.getPrivate());
    String other = P256.encodePublic(two.getPublic());
    assertThatThrownBy(() -> new JobKeys(profile("local"), JSON, "job-1", privateKey, ""))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new JobKeys(profile("local"), JSON, "job-1", privateKey, other))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new JobKeys(profile("local"), JSON, "job-1", "x", other))
        .isInstanceOf(IllegalStateException.class);
  }
}
