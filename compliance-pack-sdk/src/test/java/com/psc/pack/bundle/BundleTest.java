package com.psc.pack.bundle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.TestPacks;
import com.psc.pack.validate.PackContent;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Canonical bundles and Ed25519 signatures (ADR-0033 §2–3; FR-PACK-03). */
class BundleTest {

  @Test
  void bundlesAreDeterministicAndRoundTrip() throws Exception {
    PackContent pack = TestPacks.load("sds-1");
    byte[] a = Bundle.build(pack);
    byte[] b = Bundle.build(TestPacks.load("sds-1"));
    assertThat(a).isEqualTo(b);
    assertThat(Bundle.read(a).files()).isEqualTo(pack.files());
    assertThat(Bundle.sha256Hex(a)).hasSize(64);
  }

  @Test
  void nonCanonicalOrForeignBundlesAreRejected() throws Exception {
    byte[] bytes = Bundle.build(TestPacks.load("sds-2"));
    String pretty = new String(bytes, StandardCharsets.UTF_8).replaceFirst("\\{", "{ ");
    assertThatThrownBy(() -> Bundle.read(pretty.getBytes(StandardCharsets.UTF_8)))
        .hasMessageContaining("canonical");
    assertThatThrownBy(
            () -> Bundle.read("{\"format\":\"zip\",\"files\":{}}".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            Bundle.read(
                "{\"files\":{},\"format\":\"psc-pack-bundle/1\",\"files\":{}}"
                    .getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void signaturesVerifyOnlyForTheSignedDigestAndTrustedKey() throws Exception {
    byte[] bytes = Bundle.build(TestPacks.load("sds-1"));
    String digest = Bundle.sha256Hex(bytes);
    KeyPair trusted = Ed25519.generate();
    KeyPair other = Ed25519.generate();
    PackVerifier verifier = Ed25519.verifier(Map.of("ops-1", trusted.getPublic()));
    PackSignature good = Ed25519.signer("ops-1", trusted.getPrivate()).sign(digest);
    assertThat(verifier.verify(good, digest)).isTrue();
    assertThat(
            verifier.verify(
                PackSignature.fromJson(good.toJson().getBytes(StandardCharsets.UTF_8)), digest))
        .isTrue();

    bytes[bytes.length / 2] ^= 1;
    assertThat(verifier.verify(good, Bundle.sha256Hex(bytes))).as("tampered bundle").isFalse();
    assertThat(verifier.verify(Ed25519.signer("ops-1", other.getPrivate()).sign(digest), digest))
        .as("untrusted key under a trusted key id")
        .isFalse();
    assertThat(verifier.verify(Ed25519.signer("ops-2", other.getPrivate()).sign(digest), digest))
        .as("unknown key id")
        .isFalse();
    assertThat(verifier.verify(new PackSignature("ops-1", "RSA", digest, good.signature()), digest))
        .isFalse();
    assertThat(
            verifier.verify(new PackSignature("ops-1", "Ed25519", digest, "not-base64!"), digest))
        .isFalse();
  }

  @Test
  void trustedKeyFilesRejectMissingOrDuplicateKeyIds() throws Exception {
    String key = Ed25519.encodePublic(Ed25519.generate().getPublic());
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Ed25519.trustedKeys(
                ("{\"keys\":[{\"keyId\":\"a\",\"publicKey\":\""
                        + key
                        + "\"},{\"keyId\":\"a\",\"publicKey\":\""
                        + key
                        + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8)))
        .hasMessageContaining("duplicate");
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            Ed25519.trustedKeys(
                ("{\"keys\":[{\"publicKey\":\"" + key + "\"}]}").getBytes(StandardCharsets.UTF_8)))
        .hasMessageContaining("keyId");
  }
}
