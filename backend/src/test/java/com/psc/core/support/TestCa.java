package com.psc.core.support;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * A throw-away certificate authority generated at test run time (EC P-256, Bouncy Castle, test
 * classpath only). Nothing is committed: keys live in memory and in temporary PKCS12 files.
 */
public final class TestCa {

  /** Password of the temporary PKCS12 files (test only, not a secret). */
  public static final String STORE_PASSWORD = "test-only-not-a-secret";

  private static final SecureRandom RANDOM = new SecureRandom();

  /** A key pair with its certificate chain (leaf first). */
  public record Issued(KeyPair keys, X509Certificate[] chain) {

    public Issued {
      chain = chain.clone();
    }

    @Override
    public X509Certificate[] chain() {
      return chain.clone();
    }

    public KeyStore keyStore() {
      try {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("key", keys.getPrivate(), STORE_PASSWORD.toCharArray(), chain);
        return store;
      } catch (GeneralSecurityException | IOException e) {
        throw new IllegalStateException(e);
      }
    }

    /** Writes a PKCS12 key store and returns its path. */
    public Path write(Path dir, String name) {
      return TestCa.write(keyStore(), dir.resolve(name + ".p12"));
    }

    /** Writes {@code <name>.crt.pem} (the leaf) and {@code <name>.key.pem} (PKCS8). */
    public Pem writePem(Path dir, String name) {
      try {
        return new Pem(
            writeText(dir.resolve(name + ".crt.pem"), pem("CERTIFICATE", chain[0].getEncoded())),
            writeText(
                dir.resolve(name + ".key.pem"),
                pem("PRIVATE KEY", keys.getPrivate().getEncoded())));
      } catch (GeneralSecurityException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** PEM files of an issued certificate and its private key. */
  public record Pem(Path certificate, Path key) {}

  /** Writes this CA's certificate as PEM (a trust anchor for TLS clients). */
  public Path writeCertificatePem(Path dir, String name) {
    try {
      return writeText(dir.resolve(name + ".pem"), pem("CERTIFICATE", certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String pem(String type, byte[] der) {
    return "-----BEGIN "
        + type
        + "-----\n"
        + java.util.Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
        + "\n-----END "
        + type
        + "-----\n";
  }

  private static Path writeText(Path file, String text) {
    try {
      return Files.writeString(file, text);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private final KeyPair keys;
  private final X509Certificate certificate;
  private final X509Certificate[] parents;

  private TestCa(KeyPair keys, X509Certificate certificate, X509Certificate... parents) {
    this.keys = keys;
    this.certificate = certificate;
    this.parents = parents.clone();
  }

  /** The chain from this CA up to its root (this CA first). */
  private X509Certificate[] caChain() {
    X509Certificate[] chain = new X509Certificate[parents.length + 1];
    chain[0] = certificate;
    System.arraycopy(parents, 0, chain, 1, parents.length);
    return chain;
  }

  private static X509Certificate[] withLeaf(X509Certificate leaf, X509Certificate[] above) {
    X509Certificate[] chain = new X509Certificate[above.length + 1];
    chain[0] = leaf;
    System.arraycopy(above, 0, chain, 1, above.length);
    return chain;
  }

  /** A subordinate CA issued by this one. */
  public TestCa intermediate(String name) {
    KeyPair sub = keyPair();
    try {
      X509v3CertificateBuilder builder =
          builder(
              certificate.getSubjectX500Principal(),
              new X500Principal("CN=" + name + ",O=PSC Test"),
              sub);
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
      builder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      return new TestCa(sub, sign(builder, keys), caChain());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A new self-signed CA with subject {@code CN=<name>,O=PSC Test}. */
  public static TestCa create(String name) {
    KeyPair keys = keyPair();
    X500Principal subject = new X500Principal("CN=" + name + ",O=PSC Test");
    try {
      X509v3CertificateBuilder builder = builder(subject, subject, keys);
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
      builder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      return new TestCa(keys, sign(builder, keys));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  public X509Certificate certificate() {
    return certificate;
  }

  /** A TLS server certificate for {@code localhost} and 127.0.0.1. */
  public Issued server() {
    try {
      KeyPair leaf = keyPair();
      X509v3CertificateBuilder builder =
          builder(certificate.getSubjectX500Principal(), new X500Principal("CN=localhost"), leaf);
      leafExtensions(builder, KeyPurposeId.id_kp_serverAuth);
      builder.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(
              new GeneralName[] {
                new GeneralName(GeneralName.dNSName, "localhost"),
                new GeneralName(
                    GeneralName.iPAddress, InetAddress.getLoopbackAddress().getHostAddress())
              }));
      return new Issued(leaf, withLeaf(sign(builder, keys), caChain()));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A TLS client certificate with the given subject distinguished name. */
  public Issued client(String subject) {
    return leaf(subject, KeyPurposeId.id_kp_clientAuth);
  }

  /** A leaf certificate with the given subject and extended key usage. */
  public Issued leaf(String subject, KeyPurposeId purpose) {
    try {
      KeyPair leaf = keyPair();
      X509v3CertificateBuilder builder =
          builder(certificate.getSubjectX500Principal(), new X500Principal(subject), leaf);
      leafExtensions(builder, purpose);
      return new Issued(leaf, withLeaf(sign(builder, keys), caChain()));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A PKCS12 trust store holding only this CA's certificate. */
  public Path writeTrustStore(Path dir, String name) {
    try {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      store.setCertificateEntry("ca", certificate);
      return write(store, dir.resolve(name + ".p12"));
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A TLS 1.3 client context that trusts {@code serverCa} and presents {@code client} (none when
   * null).
   */
  public static SSLContext clientContext(Issued client, TestCa serverCa) {
    try {
      KeyStore trust = KeyStore.getInstance("PKCS12");
      trust.load(null, null);
      trust.setCertificateEntry("ca", serverCa.certificate);
      TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
      tmf.init(trust);
      KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
      KeyStore empty = KeyStore.getInstance("PKCS12");
      empty.load(null, null);
      kmf.init(empty, new char[0]);
      SSLContext context = SSLContext.getInstance("TLSv1.3");
      javax.net.ssl.KeyManager[] managers =
          client == null
              ? kmf.getKeyManagers()
              : new javax.net.ssl.KeyManager[] {new AlwaysPresent(client)};
      context.init(managers, tmf.getTrustManagers(), RANDOM);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Presents the certificate whatever CAs the server advertises (JSSE clients otherwise withhold a
   * certificate from an unadvertised CA), so tests reach the server's own chain validation the way
   * a hostile client would.
   */
  private static final class AlwaysPresent extends javax.net.ssl.X509ExtendedKeyManager {
    private static final String ALIAS = "client";
    private final Issued client;

    AlwaysPresent(Issued client) {
      this.client = client;
    }

    @Override
    public String chooseEngineClientAlias(
        String[] keyType, java.security.Principal[] issuers, javax.net.ssl.SSLEngine engine) {
      return ALIAS;
    }

    @Override
    public String chooseClientAlias(
        String[] keyType, java.security.Principal[] issuers, java.net.Socket socket) {
      return ALIAS;
    }

    @Override
    public String[] getClientAliases(String keyType, java.security.Principal[] issuers) {
      return new String[] {ALIAS};
    }

    @Override
    public String[] getServerAliases(String keyType, java.security.Principal[] issuers) {
      return new String[0];
    }

    @Override
    public String chooseServerAlias(
        String keyType, java.security.Principal[] issuers, java.net.Socket socket) {
      return null;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      return ALIAS.equals(alias) ? client.chain() : null;
    }

    @Override
    public java.security.PrivateKey getPrivateKey(String alias) {
      return ALIAS.equals(alias) ? client.keys().getPrivate() : null;
    }
  }

  // ---------- Helpers ----------

  private static KeyPair keyPair() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static X509v3CertificateBuilder builder(
      X500Principal issuer, X500Principal subject, KeyPair keys) throws IOException {
    Instant now = Instant.now();
    X509v3CertificateBuilder builder =
        new JcaX509v3CertificateBuilder(
            issuer,
            new BigInteger(64, RANDOM).add(BigInteger.ONE),
            Date.from(now.minus(Duration.ofHours(1))),
            Date.from(now.plus(Duration.ofDays(1))),
            subject,
            keys.getPublic());
    try {
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          new JcaX509ExtensionUtils().createSubjectKeyIdentifier(keys.getPublic()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return builder;
  }

  private static void leafExtensions(X509v3CertificateBuilder builder, KeyPurposeId purpose)
      throws IOException {
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
    builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
    builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(purpose));
  }

  private static X509Certificate sign(X509v3CertificateBuilder builder, KeyPair issuer) {
    try {
      return new JcaX509CertificateConverter()
          .getCertificate(
              builder.build(
                  new JcaContentSignerBuilder("SHA256withECDSA").build(issuer.getPrivate())));
    } catch (OperatorCreationException | GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Path write(KeyStore store, Path file) {
    try (OutputStream out = Files.newOutputStream(file)) {
      store.store(out, STORE_PASSWORD.toCharArray());
      return file;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
