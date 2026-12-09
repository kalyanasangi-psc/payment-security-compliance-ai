package com.psc.core.identityaccess.internal.listener;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;

/**
 * Mutual-TLS connector machinery shared by the internal service listeners (pipeline 1.5c, agent
 * tools 1.6a): TLS 1.3 only, a trust store of exactly one CA, a server key store with exactly one
 * key, client certificates requested ("optional" at the TLS layer so that a missing certificate is
 * refused and audited by the listener's security chain), every refused chain audited by fingerprint
 * only, and a bounded connector.
 */
final class MutualTls {

  static final String TLS_PROTOCOL = "TLSv1.3";
  private static final int MAX_DETAIL = 200;
  private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";
  private static final int KEY_CERT_SIGN = 5;
  private static final int SESSION_TIMEOUT_SECONDS = 300;
  private static final int SESSION_CACHE_SIZE = 1000;

  private MutualTls() {}

  /** Loads a PKCS12 store; {@code label} names the listener in errors. */
  static KeyStore load(String file, String password, String label) {
    try (InputStream in = Files.newInputStream(Path.of(file))) {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(in, password.isEmpty() ? null : password.toCharArray());
      return store;
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException("cannot load " + label + " key or trust store " + file, e);
    }
  }

  /**
   * The trust store holds exactly one certificate, the CA: a CA certificate with the keyCertSign
   * usage, no private keys (review 1.5c M4).
   */
  static X509Certificate trustAnchor(KeyStore store, String label) {
    try {
      List<String> aliases = Collections.list(store.aliases());
      if (aliases.size() != 1 || !store.isCertificateEntry(aliases.get(0))) {
        throw new IllegalStateException(
            label + " trust store must hold exactly one CA certificate and no keys");
      }
      if (!(store.getCertificate(aliases.get(0)) instanceof X509Certificate ca)
          || ca.getBasicConstraints() < 0
          || ca.getKeyUsage() == null
          || !ca.getKeyUsage()[KEY_CERT_SIGN]) {
        throw new IllegalStateException(label + " trust store entry is not a CA certificate");
      }
      return ca;
    } catch (KeyStoreException e) {
      throw new IllegalStateException("cannot read the " + label + " trust store", e);
    }
  }

  /**
   * Why a verified leaf is not acceptable as a client certificate, if it is not: it must be issued
   * directly by the CA (no intermediates; {@code issuerReason} otherwise), must not be a CA itself,
   * and must carry the {@code clientAuth} extended key usage (review 1.5c M4).
   */
  static Optional<String> leafProblem(
      X509Certificate leaf, X500Principal anchor, String issuerReason) {
    if (!leaf.getIssuerX500Principal().equals(anchor)) {
      return Optional.of(issuerReason);
    }
    if (leaf.getBasicConstraints() >= 0) {
      return Optional.of("not_a_client_certificate");
    }
    try {
      List<String> usages = leaf.getExtendedKeyUsage();
      if (usages == null || !usages.contains(CLIENT_AUTH)) {
        return Optional.of("not_a_client_certificate");
      }
    } catch (CertificateParsingException e) {
      return Optional.of("not_a_client_certificate");
    }
    return Optional.empty();
  }

  /**
   * Audit details of a presented certificate (review 1.5c M2): its SHA-256 fingerprint, and the
   * issuer only when it is the listener's CA. No attacker-chosen certificate text is stored.
   */
  static Map<String, String> certificateDetails(X509Certificate leaf, X500Principal anchor) {
    Map<String, String> details = new HashMap<>();
    details.put("certificateSha256", fingerprint(leaf));
    details.put(
        "issuer",
        anchor != null && anchor.equals(leaf.getIssuerX500Principal())
            ? clip(anchor.getName())
            : "unrecognised");
    return details;
  }

  /** Lower-case hex SHA-256 of the certificate's DER encoding. */
  static String fingerprint(X509Certificate certificate) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      return "unavailable";
    }
  }

  /** Printable, bounded form of a configuration- or network-derived string for audit details. */
  static String clip(String value) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < value.length() && out.length() < MAX_DETAIL; i++) {
      char c = value.charAt(i);
      out.append(c >= 0x20 && c < 0x7f ? c : '?');
    }
    return out.toString();
  }

  /** A bounded TLS 1.3 connector with our own key and auditing trust managers. */
  static Connector connector(
      int port,
      KeyStore trustStore,
      KeyStore keyStore,
      String keyPassword,
      RefusalAudit refusals,
      X509Certificate ca,
      String label) {
    try {
      KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
      keys.init(keyStore, keyPassword.toCharArray());
      X509ExtendedKeyManager keyManager = only(keys.getKeyManagers(), X509ExtendedKeyManager.class);
      String alias = serverAlias(keyStore, label);
      X509Certificate[] chain =
          java.util.Arrays.stream(keyStore.getCertificateChain(alias))
              .map(X509Certificate.class::cast)
              .toArray(X509Certificate[]::new);
      TrustManagerFactory trust = TrustManagerFactory.getInstance("PKIX");
      trust.init(trustStore);
      AuditingTrustManager trustManager =
          new AuditingTrustManager(
              only(trust.getTrustManagers(), X509ExtendedTrustManager.class),
              refusals,
              ca.getSubjectX500Principal());
      SSLContext context = SSLContext.getInstance(TLS_PROTOCOL);
      context.init(
          new javax.net.ssl.KeyManager[] {keyManager}, new TrustManager[] {trustManager}, null);
      // Tomcat configures the session cache only on contexts it builds itself (review 1.5c L3).
      context.getServerSessionContext().setSessionTimeout(SESSION_TIMEOUT_SECONDS);
      context.getServerSessionContext().setSessionCacheSize(SESSION_CACHE_SIZE);

      Connector result = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
      result.setPort(port);
      result.setScheme("https");
      result.setSecure(true);
      result.setProperty("SSLEnabled", "true");
      // A small internal listener: bounded threads and connections (review 1.5c M1).
      result.setProperty("maxThreads", "16");
      result.setProperty("maxConnections", "64");
      result.setProperty("acceptCount", "16");
      result.setProperty("connectionTimeout", "5000");
      result.setProperty("keepAliveTimeout", "5000");
      SSLHostConfig ssl = new SSLHostConfig();
      ssl.setProtocols(TLS_PROTOCOL);
      ssl.setCertificateVerification("optional");
      SSLHostConfigCertificate certificate =
          new SSLHostConfigCertificate(ssl, SSLHostConfigCertificate.Type.UNDEFINED);
      certificate.setSslContext(new FixedSslContext(context, chain, trustManager));
      ssl.addCertificate(certificate);
      result.addSslHostConfig(ssl);
      return result;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("cannot configure the " + label + " listener's TLS", e);
    }
  }

  private static String serverAlias(KeyStore store, String label) throws GeneralSecurityException {
    Set<String> keys = new HashSet<>();
    for (String alias : Collections.list(store.aliases())) {
      if (store.isKeyEntry(alias)) {
        keys.add(alias);
      }
    }
    if (keys.size() != 1) {
      throw new IllegalStateException(label + " key store must hold exactly one private key");
    }
    return keys.iterator().next();
  }

  private static <T> T only(Object[] managers, Class<T> type) {
    for (Object manager : managers) {
      if (type.isInstance(manager)) {
        return type.cast(manager);
      }
    }
    throw new IllegalStateException("no " + type.getSimpleName() + " available");
  }

  /**
   * PKIX validation of client chains against the trust store; a refused chain is audited (platform
   * event, no tenant) before the handshake fails. The server never acts as a TLS client.
   */
  private static final class AuditingTrustManager extends X509ExtendedTrustManager {

    private final X509ExtendedTrustManager delegate;
    private final RefusalAudit refusals;
    private final X500Principal anchor;

    AuditingTrustManager(
        X509ExtendedTrustManager delegate, RefusalAudit refusals, X500Principal anchor) {
      this.delegate = delegate;
      this.refusals = refusals;
      this.anchor = anchor;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      present(chain);
      try {
        delegate.checkClientTrusted(chain, authType, engine);
      } catch (CertificateException e) {
        refuse(chain, engine == null ? null : engine.getPeerHost());
        throw e;
      }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      present(chain);
      try {
        delegate.checkClientTrusted(chain, authType, socket);
      } catch (CertificateException e) {
        refuse(chain, socket == null ? null : String.valueOf(socket.getInetAddress()));
        throw e;
      }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      present(chain);
      try {
        delegate.checkClientTrusted(chain, authType);
      } catch (CertificateException e) {
        refuse(chain, null);
        throw e;
      }
    }

    /** JSSE does not call a trust manager without a chain; kept as a fail-closed guard. */
    private void present(X509Certificate[] chain) throws CertificateException {
      if (chain == null || chain.length == 0) {
        refusals.refuse("untrusted_client_certificate", Map.of());
        throw new CertificateException("empty client certificate chain");
      }
    }

    private void refuse(X509Certificate[] chain, String peer) {
      Map<String, String> details = certificateDetails(chain[0], anchor);
      if (peer != null) {
        details.put("remote", clip(peer));
      }
      refusals.refuse("untrusted_client_certificate", details);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      throw new CertificateException("an internal listener is never a TLS client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      throw new CertificateException("an internal listener is never a TLS client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      throw new CertificateException("an internal listener is never a TLS client");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return delegate.getAcceptedIssuers();
    }
  }

  /** Tomcat's SSL context port over a fully built JSSE context (our key and trust managers). */
  private static final class FixedSslContext implements org.apache.tomcat.util.net.SSLContext {

    private final SSLContext context;
    private final X509Certificate[] chain;
    private final X509ExtendedTrustManager trust;

    FixedSslContext(SSLContext context, X509Certificate[] chain, X509ExtendedTrustManager trust) {
      this.context = context;
      this.chain = chain.clone();
      this.trust = trust;
    }

    @Override
    public void init(
        javax.net.ssl.KeyManager[] kms, TrustManager[] tms, java.security.SecureRandom sr) {
      throw new IllegalStateException("the listener's SSL context is initialised at construction");
    }

    @Override
    public void destroy() {
      // Nothing held beyond the JSSE context.
    }

    @Override
    public SSLSessionContext getServerSessionContext() {
      return context.getServerSessionContext();
    }

    @Override
    public SSLEngine createSSLEngine() {
      return context.createSSLEngine();
    }

    @Override
    public SSLServerSocketFactory getServerSocketFactory() {
      return context.getServerSocketFactory();
    }

    @Override
    public SSLParameters getSupportedSSLParameters() {
      return context.getSupportedSSLParameters();
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      return chain.clone();
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return trust.getAcceptedIssuers();
    }
  }
}
