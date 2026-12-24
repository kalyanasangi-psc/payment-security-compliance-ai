package com.psc.core.identityaccess.internal.obo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.identityaccess.OboCall;
import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.identityaccess.OboToken;
import com.psc.pack.crypto.P256;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.node.ObjectNode;

/** OBO token format and strict validation (ADR-0018 rev 3, ADR-0028 §3; increment 1.6a). */
class OboTokensTest {

  private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");
  private static final String THUMBPRINT = "A".repeat(43);

  private final OboKeys keys = keys("test", "", "", "");
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private final OboTokens tokens = new OboTokens(keys, clock);
  private final OboValidator validator = new OboValidator(keys, clock);

  private static OboKeys keys(String profile, String kid, String privateKey, String publicKey) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profile);
    return new OboKeys(environment, kid, privateKey, publicKey);
  }

  private static OboIssuer.Grant grant(Instant notAfter) {
    return new OboIssuer.Grant(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        Set.of(UUID.randomUUID()),
        UUID.randomUUID(),
        UUID.randomUUID(),
        1,
        "scoping_applicability",
        List.of("propose_applicability", "get_requirement"),
        THUMBPRINT,
        notAfter);
  }

  private String reason(String token) {
    return validator.verify(token).reason();
  }

  @Test
  void mintedTokensVerifyAndCarryTheGrant() {
    OboIssuer.Grant grant = grant(NOW.plusSeconds(3600));
    OboToken token = tokens.mint(grant);
    assertThat(token.toString()).doesNotContain(token.value());
    assertThat(token.expiresAt()).isEqualTo(NOW.plus(OboIssuer.LIFETIME));
    ObjectNode header = OboTestTokens.header(token.value());
    assertThat(header.path("alg").asString()).isEqualTo("ES256");
    assertThat(header.path("typ").asString()).isEqualTo("obo+jwt");
    OboCall call = validator.verify(token.value()).call().orElseThrow();
    assertThat(call.tenantId()).isEqualTo(grant.tenantId());
    assertThat(call.threadId()).isEqualTo(grant.threadId());
    assertThat(call.tools()).containsExactly("get_requirement", "propose_applicability");
    assertThat(call.certificateThumbprint()).isEqualTo(THUMBPRINT);
    assertThat(call.segment()).isEqualTo(1);
  }

  @Test
  void tokensNeverOutliveTheSegmentAndNeverCarryCoreOnlyTools() {
    assertThat(tokens.mint(grant(NOW.plusSeconds(60))).expiresAt()).isEqualTo(NOW.plusSeconds(60));
    assertThatThrownBy(() -> tokens.mint(grant(NOW))).isInstanceOf(IllegalArgumentException.class);
    OboIssuer.Grant g = grant(NOW.plusSeconds(600));
    assertThatThrownBy(() ->
            tokens.mint(
                new OboIssuer.Grant(
                    g.tenantId(),
                    g.userId(),
                    g.membershipId(),
                    g.productScope(),
                    g.assessmentVersionId(),
                    g.threadId(),
                    g.segment(),
                    g.graph(),
                    List.of("submit_security_test"),
                    THUMBPRINT,
                    g.notAfter())))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void strictValidationRefusesEveryDeviation() {
    String valid = tokens.mint(grant(NOW.plusSeconds(3600))).value();
    ObjectNode header = OboTestTokens.header(valid);
    ObjectNode claims = OboTestTokens.claims(valid);

    assertThat(reason(tokens.sign(header.deepCopy().put("alg", "none"), claims)))
        .isEqualTo("bad_algorithm");
    assertThat(reason(tokens.sign(header.deepCopy().put("alg", "EdDSA"), claims)))
        .as("the former algorithm")
        .isEqualTo("bad_algorithm");
    assertThat(reason(tokens.sign(header.deepCopy().put("typ", "JWT"), claims)))
        .isEqualTo("wrong_type");
    assertThat(reason(tokens.sign(header.deepCopy().put("kid", "other"), claims)))
        .isEqualTo("unknown_key");
    assertThat(reason(tokens.sign(header.deepCopy().put("jku", "x"), claims)))
        .isEqualTo("bad_header");
    assertThat(reason(tokens.sign(header, claims.deepCopy().put("aud", "psc-api"))))
        .isEqualTo("wrong_audience");
    assertThat(reason(tokens.sign(header, claims.deepCopy().put("iss", "other"))))
        .isEqualTo("wrong_issuer");
    assertThat(reason(tokens.sign(header, claims.deepCopy().put("extra", "x"))))
        .isEqualTo("bad_claims");
    long iat = claims.path("iat").asLong();
    assertThat(reason(tokens.sign(header, claims.deepCopy().put("exp", iat + 3600))))
        .isEqualTo("bad_lifetime");
    assertThat(
            reason(
                tokens.sign(
                    header, claims.deepCopy().put("iat", iat - 1000).put("exp", iat - 500))))
        .isEqualTo("expired");
    assertThat(
            reason(
                tokens.sign(header, claims.deepCopy().put("iat", iat + 600).put("exp", iat + 900))))
        .isEqualTo("not_yet_valid");
    ObjectNode coreOnly = claims.deepCopy();
    coreOnly.putArray("tools").add("submit_security_test");
    assertThat(reason(tokens.sign(header, coreOnly))).isEqualTo("bad_claims");

    // Duplicate members are refused even though the signature is good.
    String claimsJson = claims.toString();
    String duplicated =
        claimsJson.replaceFirst("\\{", "{\"tenant\":\"" + UUID.randomUUID() + "\",");
    assertThat(reason(tokens.signRaw(header.toString().getBytes(), duplicated.getBytes())))
        .isEqualTo("malformed");

    // A flipped signature byte, a truncated token, an oversize token, garbage.
    String[] parts = valid.split("\\.");
    byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
    signature[0] ^= 1;
    String flipped =
        parts[0]
            + "."
            + parts[1]
            + "."
            + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    assertThat(reason(flipped)).isEqualTo("bad_signature");
    assertThat(reason(withSignature(valid, new byte[64]))).isEqualTo("bad_signature");
    assertThat(reason(withSignature(valid, new byte[63]))).isEqualTo("malformed");
    assertThat(reason(parts[0] + "." + parts[1])).isEqualTo("malformed");
    assertThat(reason("a".repeat(9000))).isEqualTo("malformed");
    assertThat(reason(null)).isEqualTo("malformed");
  }

  private static String withSignature(String token, byte[] signature) {
    return token.substring(0, token.lastIndexOf('.') + 1)
        + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
  }

  /** (r, n - s) is valid too, so a token is identified by its jti, never by its signature. */
  @Test
  void aMirroredSignatureIsTheSameToken() {
    OboToken token = tokens.mint(grant(NOW.plusSeconds(600)));
    String value = token.value();
    byte[] raw = Base64.getUrlDecoder().decode(value.substring(value.lastIndexOf('.') + 1));
    BigInteger order = ((ECPublicKey) P256.generate().getPublic()).getParams().getOrder();
    BigInteger s = order.subtract(new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)));
    byte[] tail = s.toByteArray();
    int skip = Math.max(0, tail.length - 32);
    Arrays.fill(raw, 32, 64, (byte) 0);
    System.arraycopy(tail, skip, raw, 64 - (tail.length - skip), tail.length - skip);
    String mirrored = withSignature(value, raw);
    assertThat(mirrored).isNotEqualTo(value);
    assertThat(validator.verify(mirrored).call().orElseThrow().jti()).isEqualTo(token.jti());
  }

  @Test
  void onlyP256KeysAreAccepted() throws Exception {
    KeyPairGenerator p384 = KeyPairGenerator.getInstance("EC");
    p384.initialize(new ECGenParameterSpec("secp384r1"));
    KeyPair good = P256.generate();
    for (KeyPair other :
        List.of(
            p384.generateKeyPair(), KeyPairGenerator.getInstance("Ed25519").generateKeyPair())) {
      assertThatThrownBy(() ->
              keys(
                  "prod",
                  "k1",
                  P256.encodePrivate(other.getPrivate()),
                  P256.encodePublic(good.getPublic())))
          .hasMessageContaining("not P-256");
      assertThatThrownBy(() ->
              keys(
                  "prod",
                  "k1",
                  P256.encodePrivate(good.getPrivate()),
                  P256.encodePublic(other.getPublic())))
          .hasMessageContaining("not P-256");
    }
  }

  @Test
  void outsideLocalAndTestAConfiguredMatchingKeyIsRequired() throws Exception {
    assertThatThrownBy(() -> keys("prod", "", "", ""))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("psc.obo.key-id");
    KeyPair one = P256.generate();
    KeyPair two = P256.generate();
    String privateOne = Base64.getEncoder().encodeToString(one.getPrivate().getEncoded());
    String publicOne = Base64.getEncoder().encodeToString(one.getPublic().getEncoded());
    String publicTwo = Base64.getEncoder().encodeToString(two.getPublic().getEncoded());
    assertThatThrownBy(() -> keys("prod", "k1", privateOne, ""))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> keys("prod", "k1", privateOne, publicTwo))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("do not match");
    OboKeys configured = keys("prod", "k1", privateOne, publicOne);
    assertThat(configured.keyId()).isEqualTo("k1");
    OboTokens issuer = new OboTokens(configured, clock);
    assertThat(
            new OboValidator(configured, clock)
                .verify(issuer.mint(grant(NOW.plusSeconds(600))).value())
                .call())
        .isPresent();
  }
}
