package com.psc.pack.bundle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.TestPacks;
import com.psc.pack.crypto.P256;
import com.psc.pack.crypto.P256Test;
import com.psc.pack.validate.PackContent;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Canonical bundles and P-256 signatures (ADR-0033 §2–3 and amendment 4; FR-PACK-03). */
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
    KeyPair trusted = P256.generate();
    KeyPair other = P256.generate();
    PackVerifier verifier = PackSignatures.verifier(Map.of("ops-1", trusted.getPublic()));
    PackSignature good = PackSignatures.signer("ops-1", trusted.getPrivate()).sign(digest);
    assertThat(verifier.verify(good, digest)).isTrue();
    assertThat(
            verifier.verify(
                PackSignature.fromJson(good.toJson().getBytes(StandardCharsets.UTF_8)), digest))
        .isTrue();

    bytes[bytes.length / 2] ^= 1;
    assertThat(verifier.verify(good, Bundle.sha256Hex(bytes))).as("tampered bundle").isFalse();
    assertThat(
            verifier.verify(
                PackSignatures.signer("ops-1", other.getPrivate()).sign(digest), digest))
        .as("untrusted key under a trusted key id")
        .isFalse();
    assertThat(
            verifier.verify(
                PackSignatures.signer("ops-2", other.getPrivate()).sign(digest), digest))
        .as("unknown key id")
        .isFalse();
    assertThat(verifier.verify(new PackSignature("ops-1", "RSA", digest, good.signature()), digest))
        .isFalse();
    assertThat(
            verifier.verify(
                new PackSignature("ops-1", "Ed25519", digest, good.signature()), digest))
        .as("the former algorithm")
        .isFalse();
    byte[] raw = Base64.getDecoder().decode(good.signature());
    assertThat(verifier.verify(withSignature(good, P256Test.der(raw)), digest)).as("DER").isFalse();
    // Also valid in ECDSA: the bundle digest is the pack's identity, never the signature.
    PackSignature mirrored = withSignature(good, P256Test.mirrored(raw));
    assertThat(mirrored.signature()).isNotEqualTo(good.signature());
    assertThat(verifier.verify(mirrored, digest)).isTrue();
    assertThat(mirrored.bundleSha256()).isEqualTo(good.bundleSha256());
    assertThat(verifier.verify(new PackSignature("ops-1", "ES256", digest, "not-base64!"), digest))
        .isFalse();
  }

  private static PackSignature withSignature(PackSignature s, byte[] signature) {
    return new PackSignature(
        s.keyId(), s.algorithm(), s.bundleSha256(), Base64.getEncoder().encodeToString(signature));
  }

  @Test
  void onlyP256KeysCanBeTrusted() throws Exception {
    for (KeyPair other : P256Test.foreignKeys()) {
      String key = P256.encodePublic(other.getPublic());
      assertThatThrownBy(() ->
              PackSignatures.trustedKeys(
                  ("{\"keys\":[{\"keyId\":\"a\",\"publicKey\":\"" + key + "\"}]}")
                      .getBytes(StandardCharsets.UTF_8)))
          .isInstanceOf(java.security.GeneralSecurityException.class);
      assertThatThrownBy(() -> PackSignatures.verifier(Map.of("a", other.getPublic())))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void malformedTrustedKeyFilesAreRefusedInOneWay() throws Exception {
    // Not malformed: the last key was revoked, and nothing is trusted.
    assertThat(PackSignatures.trustedKeys("{\"keys\":[]}".getBytes(StandardCharsets.UTF_8)))
        .isEmpty();
    for (String file :
        new String[] {
          "",
          "{",
          "{}",
          "{\"keys\":{}}",
          "{\"keys\":[],\"keys\":[]}",
          "{\"keys\":[{\"keyId\":\"a\"}]}",
          "{\"keys\":[{\"keyId\":\"a\",\"publicKey\":\"not-base64!\"}]}"
        }) {
      assertThatThrownBy(() -> PackSignatures.trustedKeys(file.getBytes(StandardCharsets.UTF_8)))
          .as(file)
          .isInstanceOf(java.security.GeneralSecurityException.class);
    }
  }

  @Test
  void trustedKeyFilesRejectMissingOrDuplicateKeyIds() throws Exception {
    String key = P256.encodePublic(P256.generate().getPublic());
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            PackSignatures.trustedKeys(
                ("{\"keys\":[{\"keyId\":\"a\",\"publicKey\":\""
                        + key
                        + "\"},{\"keyId\":\"a\",\"publicKey\":\""
                        + key
                        + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8)))
        .hasMessageContaining("duplicate");
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            PackSignatures.trustedKeys(
                ("{\"keys\":[{\"publicKey\":\"" + key + "\"}]}").getBytes(StandardCharsets.UTF_8)))
        .hasMessageContaining("keyId");
  }
}
