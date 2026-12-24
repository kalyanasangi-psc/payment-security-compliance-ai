package com.psc.pack.crypto;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * ECDSA on P-256 with SHA-256, in the form JOSE calls ES256: a signature is exactly 64 bytes,
 * {@code r} then {@code s} (D-23, ADR-0018 amendment 3, ADR-0033 amendment 4). Used for packs and,
 * by Core, for OBO tokens. Keys are base64 PKCS#8 / X.509.
 *
 * <p>Keys are checked when they are loaded, because the JDK accepts any curve and a public point
 * that is not on it. An ECDSA signature is not unique for a message: never use one as an
 * identifier.
 */
public final class P256 {

  /** The algorithm name in tokens and pack signatures. */
  public static final String ALGORITHM = "ES256";

  /** Length of a signature in bytes. */
  public static final int SIGNATURE_BYTES = 64;

  private static final String KEY_TYPE = "EC";
  private static final String CURVE = "secp256r1";
  private static final String JCA_SIGNATURE = "SHA256withECDSAinP1363Format";
  private static final ECParameterSpec PARAMETERS = parameters();

  private P256() {}

  public static KeyPair generate() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance(KEY_TYPE);
      generator.initialize(new ECGenParameterSpec(CURVE));
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("P-256 is not available", e);
    }
  }

  public static String encodePrivate(PrivateKey key) {
    return Base64.getEncoder().encodeToString(key.getEncoded());
  }

  public static String encodePublic(PublicKey key) {
    return Base64.getEncoder().encodeToString(key.getEncoded());
  }

  /** Reads a base64 PKCS#8 key; refuses anything but a P-256 private key. */
  public static PrivateKey decodePrivate(String base64) throws GeneralSecurityException {
    PrivateKey key =
        KeyFactory.getInstance(KEY_TYPE)
            .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
    return requirePrivate(key);
  }

  private static PrivateKey requirePrivate(PrivateKey key) throws InvalidKeyException {
    if (!(key instanceof ECPrivateKey ec)
        || !isP256(ec.getParams())
        || ec.getS().signum() <= 0
        || ec.getS().compareTo(PARAMETERS.getOrder()) >= 0) {
      throw new InvalidKeyException("not a P-256 private key");
    }
    return key;
  }

  /** Reads a base64 X.509 key; refuses anything but a P-256 public key on the curve. */
  public static PublicKey decodePublic(String base64) throws GeneralSecurityException {
    return requirePublic(
        KeyFactory.getInstance(KEY_TYPE)
            .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64.trim()))));
  }

  /** The key itself, if it is a P-256 public key whose point is on the curve. */
  public static PublicKey requirePublic(PublicKey key) throws InvalidKeyException {
    if (!(key instanceof ECPublicKey ec) || !isP256(ec.getParams()) || !onCurve(ec.getW())) {
      throw new InvalidKeyException("not a P-256 public key");
    }
    return key;
  }

  /** Signs {@code message} (hashed here, once) with a P-256 key; the result is always 64 bytes. */
  public static byte[] sign(PrivateKey key, byte[] message) {
    try {
      Signature signature = Signature.getInstance(JCA_SIGNATURE);
      signature.initSign(requirePrivate(key));
      signature.update(message);
      return signature.sign();
    } catch (InvalidKeyException e) {
      throw new IllegalArgumentException("not a P-256 private key", e);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("signing failed", e);
    }
  }

  /** True only for a 64-byte signature of {@code message} by {@code key}. */
  public static boolean verify(PublicKey key, byte[] message, byte[] signatureBytes) {
    if (signatureBytes.length != SIGNATURE_BYTES) {
      return false;
    }
    try {
      Signature signature = Signature.getInstance(JCA_SIGNATURE);
      signature.initVerify(requirePublic(key));
      signature.update(message);
      return signature.verify(signatureBytes);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static ECParameterSpec parameters() {
    try {
      AlgorithmParameters parameters = AlgorithmParameters.getInstance(KEY_TYPE);
      parameters.init(new ECGenParameterSpec(CURVE));
      return parameters.getParameterSpec(ECParameterSpec.class);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("P-256 is not available", e);
    }
  }

  private static boolean isP256(ECParameterSpec spec) {
    return spec != null
        && PARAMETERS.getCurve().equals(spec.getCurve())
        && PARAMETERS.getGenerator().equals(spec.getGenerator())
        && PARAMETERS.getOrder().equals(spec.getOrder())
        && PARAMETERS.getCofactor() == spec.getCofactor();
  }

  private static boolean onCurve(ECPoint point) {
    if (ECPoint.POINT_INFINITY.equals(point)) {
      return false;
    }
    BigInteger p = ((ECFieldFp) PARAMETERS.getCurve().getField()).getP();
    BigInteger x = point.getAffineX();
    BigInteger y = point.getAffineY();
    if (x.signum() < 0 || y.signum() < 0 || x.compareTo(p) >= 0 || y.compareTo(p) >= 0) {
      return false;
    }
    BigInteger right =
        x.modPow(BigInteger.valueOf(3), p)
            .add(PARAMETERS.getCurve().getA().multiply(x))
            .add(PARAMETERS.getCurve().getB())
            .mod(p);
    return y.multiply(y).mod(p).equals(right);
  }
}
