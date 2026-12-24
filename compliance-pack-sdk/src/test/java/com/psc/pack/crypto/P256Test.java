package com.psc.pack.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/** P-256 keys and signatures: one curve, one encoding (D-23). */
public class P256Test {

  private static final byte[] MESSAGE = "message".getBytes(StandardCharsets.US_ASCII);

  /** Keys that must be refused wherever a P-256 key is expected. */
  public static List<KeyPair> foreignKeys() throws GeneralSecurityException {
    KeyPairGenerator p384 = KeyPairGenerator.getInstance("EC");
    p384.initialize(new ECGenParameterSpec("secp384r1"));
    KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
    rsa.initialize(2048);
    return List.of(
        p384.generateKeyPair(),
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair(),
        rsa.generateKeyPair());
  }

  /** The other valid ECDSA signature for the same message: (r, n - s). */
  public static byte[] mirrored(byte[] raw) {
    BigInteger order = ((ECPublicKey) P256.generate().getPublic()).getParams().getOrder();
    BigInteger s = order.subtract(new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)));
    byte[] out = raw.clone();
    for (int i = 0; i < 32; i++) {
      out[63 - i] = s.shiftRight(8 * i).byteValue();
    }
    return out;
  }

  /** The same signature as KMS and the JDK's default would return it. */
  public static byte[] der(byte[] raw) {
    byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32)).toByteArray();
    byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64)).toByteArray();
    java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(6 + r.length + s.length);
    out.put((byte) 0x30).put((byte) (4 + r.length + s.length));
    out.put((byte) 2).put((byte) r.length).put(r).put((byte) 2).put((byte) s.length).put(s);
    return out.array();
  }

  @Test
  void signaturesAreSixtyFourBytesAndVerifyOnlyForTheirMessageAndKey() {
    KeyPair pair = P256.generate();
    // A short r or s appears about once in 128 signatures; the length must not change.
    for (int i = 0; i < 1000; i++) {
      byte[] message = {(byte) i, (byte) (i >> 8)};
      byte[] signature = P256.sign(pair.getPrivate(), message);
      assertThat(signature).hasSize(P256.SIGNATURE_BYTES);
      assertThat(P256.verify(pair.getPublic(), message, signature)).isTrue();
    }
    byte[] good = P256.sign(pair.getPrivate(), MESSAGE);
    assertThat(P256.verify(P256.generate().getPublic(), MESSAGE, good)).isFalse();
    assertThat(P256.verify(pair.getPublic(), new byte[] {1}, good)).isFalse();
    assertThat(P256.verify(pair.getPublic(), MESSAGE, mirrored(good))).isTrue();
  }

  @Test
  void otherEncodingsAndDegenerateValuesAreRefused() {
    KeyPair pair = P256.generate();
    byte[] good = P256.sign(pair.getPrivate(), MESSAGE);
    byte[] order =
        ((ECPublicKey) pair.getPublic())
            .getParams()
            .getOrder()
            .toByteArray(); // 33 bytes, leading 0
    byte[] orders = new byte[64];
    System.arraycopy(order, 1, orders, 0, 32);
    System.arraycopy(order, 1, orders, 32, 32);
    byte[] zeroS = good.clone();
    Arrays.fill(zeroS, 32, 64, (byte) 0);
    byte[] zeroR = good.clone();
    Arrays.fill(zeroR, 0, 32, (byte) 0);
    for (byte[] bad :
        List.of(
            der(good),
            new byte[0],
            new byte[64],
            orders,
            zeroS,
            zeroR,
            Arrays.copyOf(good, 63),
            Arrays.copyOf(good, 65),
            Arrays.copyOf(good, 66))) {
      assertThat(P256.verify(pair.getPublic(), MESSAGE, bad)).isFalse();
    }
  }

  @Test
  void keysRoundTripAndOnlyP256IsLoaded() throws Exception {
    KeyPair pair = P256.generate();
    byte[] signature =
        P256.sign(P256.decodePrivate(P256.encodePrivate(pair.getPrivate())), MESSAGE);
    PublicKey loaded = P256.decodePublic(P256.encodePublic(pair.getPublic()));
    assertThat(P256.verify(loaded, MESSAGE, signature)).isTrue();
    for (KeyPair other : foreignKeys()) {
      assertThatThrownBy(() -> P256.decodePublic(P256.encodePublic(other.getPublic())))
          .isInstanceOf(GeneralSecurityException.class);
      assertThatThrownBy(() -> P256.decodePrivate(P256.encodePrivate(other.getPrivate())))
          .isInstanceOf(GeneralSecurityException.class);
      assertThat(P256.verify(other.getPublic(), MESSAGE, signature)).isFalse();
      assertThatThrownBy(() -> P256.sign(other.getPrivate(), MESSAGE))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void aPointThatIsNotOnTheCurveIsRefused() {
    byte[] encoded = P256.generate().getPublic().getEncoded();
    encoded[encoded.length - 1] ^= 1;
    assertThatThrownBy(() -> P256.decodePublic(Base64.getEncoder().encodeToString(encoded)))
        .isInstanceOf(GeneralSecurityException.class);
  }
}
