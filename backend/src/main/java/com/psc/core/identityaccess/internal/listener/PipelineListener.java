package com.psc.core.identityaccess.internal.listener;

import com.psc.core.audit.AuditLog;
import com.psc.core.shared.security.PipelineIdentity;
import jakarta.servlet.http.HttpServletRequest;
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
import java.util.EnumMap;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * The pipeline listener (increment 1.5c, INTERNAL_PIPELINE_CONTRACT.md): a third connector in the
 * same process, TLS 1.3 only, that serves {@code /internal/**} and nothing else. Each pipeline
 * stage presents its own client certificate; the certificate's chain is verified against the
 * pipeline trust store during the handshake and its exact subject maps to one {@link
 * PipelineIdentity}.
 *
 * <p>Client certificates are requested ("optional" at the TLS layer) rather than required so that a
 * connection without one reaches {@link PipelineSecurityConfig} and is refused there with an audit
 * event; a certificate that does not chain to the trust store fails the handshake and is audited by
 * the trust manager. Every refusal before an identity is known is audited through the bounded
 * {@link RefusalAudit}, with a certificate fingerprint instead of certificate text. No request on
 * this listener is served without a verified, mapped certificate issued directly by the pipeline
 * CA.
 *
 * <p>Outside the local and test profiles the application refuses to start without the trust store
 * (exactly one CA certificate), the server key store, both store passwords and all three subjects.
 * In local and test the listener is off unless the trust store is configured.
 */
@Component
public class PipelineListener implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

  /** Path prefix served only on the pipeline listener. */
  public static final String INTERNAL = "/internal/";

  private static final Logger LOG = LoggerFactory.getLogger(PipelineListener.class);
  private static final String IDENTITY_ATTRIBUTE = PipelineListener.class.getName() + ".identity";
  private static final String TLS_PROTOCOL = "TLSv1.3";
  private static final int MAX_DETAIL = 200;
  private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";
  private static final int KEY_CERT_SIGN = 5;
  private static final int SESSION_TIMEOUT_SECONDS = 300;
  private static final int SESSION_CACHE_SIZE = 1000;

  private final Connector connector;
  private final Map<PipelineIdentity, X500Principal> subjects;
  private final X500Principal anchor;
  private final RefusalAudit refusals;

  public PipelineListener(
      Environment environment,
      ObjectProvider<AuditLog> audit,
      @Value("${psc.pipeline.port:8082}") int port,
      @Value("${psc.pipeline.trust-store:}") String trustStore,
      @Value("${psc.pipeline.trust-store-password:}") String trustStorePassword,
      @Value("${psc.pipeline.key-store:}") String keyStore,
      @Value("${psc.pipeline.key-store-password:}") String keyStorePassword,
      @Value("${psc.pipeline.subjects.scanner:}") String scanner,
      @Value("${psc.pipeline.subjects.parser:}") String parser,
      @Value("${psc.pipeline.subjects.dlp:}") String dlp) {
    boolean localOrTest = environment.acceptsProfiles(Profiles.of("local | test"));
    this.refusals = new RefusalAudit(audit, System::nanoTime);
    if (trustStore.isBlank()) {
      if (!localOrTest) {
        throw new IllegalStateException(
            "psc.pipeline.trust-store is required outside the local and test profiles");
      }
      LOG.warn("Pipeline listener disabled: psc.pipeline.trust-store is not set (local/test)");
      this.connector = null;
      this.subjects = Map.of();
      this.anchor = null;
      return;
    }
    this.subjects = subjects(scanner, parser, dlp);
    if (keyStore.isBlank()) {
      throw new IllegalStateException("psc.pipeline.key-store is required with a trust store");
    }
    // A password-less PKCS12 store skips its integrity check (review 1.5c L6).
    if (!localOrTest && (trustStorePassword.isBlank() || keyStorePassword.isBlank())) {
      throw new IllegalStateException(
          "psc.pipeline trust-store and key-store passwords are required outside local and test");
    }
    KeyStore trust = load(trustStore, trustStorePassword);
    X509Certificate ca = trustAnchor(trust);
    this.anchor = ca.getSubjectX500Principal();
    this.connector =
        connector(port, trust, load(keyStore, keyStorePassword), keyStorePassword, refusals, ca);
  }

  @Override
  public void customize(TomcatServletWebServerFactory factory) {
    if (connector != null) {
      factory.addAdditionalConnectors(connector);
    }
  }

  /** Whether the listener runs (always, outside local and test). */
  public boolean enabled() {
    return connector != null;
  }

  /** The bound port (resolved after start-up; tests use port 0); -1 when disabled. */
  public int port() {
    return connector == null ? -1 : connector.getLocalPort();
  }

  public boolean isPipeline(HttpServletRequest request) {
    int local = port();
    return local > 0 && request.getLocalPort() == local;
  }

  /** True for internal paths, matched on the canonical form like admin paths. */
  public static boolean isInternalPath(String uri) {
    String path = AdminListener.canonical(uri);
    return path.startsWith(INTERNAL) || path.equals(INTERNAL.substring(0, INTERNAL.length() - 1));
  }

  /** Bounded audit of refusals before an identity is established. */
  RefusalAudit refusals() {
    return refusals;
  }

  /**
   * Why a verified leaf is not acceptable as a pipeline client certificate, if it is not: it must
   * be issued directly by the pipeline CA (no intermediates), must not be a CA itself, and must
   * carry the {@code clientAuth} extended key usage (review 1.5c M4).
   */
  Optional<String> leafProblem(X509Certificate leaf) {
    if (!leaf.getIssuerX500Principal().equals(anchor)) {
      return Optional.of("issuer_not_pipeline_ca");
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
   * issuer only when it is the pipeline CA. No attacker-chosen certificate text is stored.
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

  Map<String, String> certificateDetails(X509Certificate leaf) {
    return certificateDetails(leaf, anchor);
  }

  private static String fingerprint(X509Certificate certificate) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      return "unavailable";
    }
  }

  /** The identity whose certificate subject equals the leaf's subject exactly, if any. */
  Optional<PipelineIdentity> identityOf(X509Certificate leaf) {
    X500Principal subject = leaf.getSubjectX500Principal();
    return subjects.entrySet().stream()
        .filter(e -> e.getValue().equals(subject))
        .map(Map.Entry::getKey)
        .findFirst();
  }

  /** The verified caller identity of a pipeline request (set by {@link PipelineSecurityConfig}). */
  public static Optional<PipelineIdentity> identity(HttpServletRequest request) {
    return request.getAttribute(IDENTITY_ATTRIBUTE) instanceof PipelineIdentity identity
        ? Optional.of(identity)
        : Optional.empty();
  }

  static void bindIdentity(HttpServletRequest request, PipelineIdentity identity) {
    request.setAttribute(IDENTITY_ATTRIBUTE, identity);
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

  // ---------- Configuration ----------

  private static Map<PipelineIdentity, X500Principal> subjects(
      String scanner, String parser, String dlp) {
    Map<PipelineIdentity, X500Principal> result = new EnumMap<>(PipelineIdentity.class);
    result.put(PipelineIdentity.SCANNER, principal("scanner", scanner));
    result.put(PipelineIdentity.PARSER, principal("parser", parser));
    result.put(PipelineIdentity.DLP, principal("dlp", dlp));
    if (new HashSet<>(result.values()).size() != result.size()) {
      throw new IllegalStateException("psc.pipeline.subjects must be distinct per identity");
    }
    return Collections.unmodifiableMap(result);
  }

  private static X500Principal principal(String identity, String subject) {
    if (subject.isBlank()) {
      throw new IllegalStateException("psc.pipeline.subjects." + identity + " is required");
    }
    try {
      return new X500Principal(subject);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(
          "psc.pipeline.subjects." + identity + " is not a distinguished name", e);
    }
  }

  private static KeyStore load(String file, String password) {
    try (InputStream in = Files.newInputStream(Path.of(file))) {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(in, password.isEmpty() ? null : password.toCharArray());
      return store;
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException("cannot load pipeline key or trust store " + file, e);
    }
  }

  private static Connector connector(
      int port,
      KeyStore trustStore,
      KeyStore keyStore,
      String keyPassword,
      RefusalAudit refusals,
      X509Certificate ca) {
    try {
      KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
      keys.init(keyStore, keyPassword.toCharArray());
      X509ExtendedKeyManager keyManager = only(keys.getKeyManagers(), X509ExtendedKeyManager.class);
      String alias = serverAlias(keyStore);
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
      throw new IllegalStateException("cannot configure the pipeline listener's TLS", e);
    }
  }

  /**
   * The trust store holds exactly one certificate, the pipeline CA: a CA certificate with the
   * keyCertSign usage, no private keys (review 1.5c M4).
   */
  private static X509Certificate trustAnchor(KeyStore store) {
    try {
      List<String> aliases = Collections.list(store.aliases());
      if (aliases.size() != 1 || !store.isCertificateEntry(aliases.get(0))) {
        throw new IllegalStateException(
            "pipeline trust store must hold exactly one CA certificate and no keys");
      }
      if (!(store.getCertificate(aliases.get(0)) instanceof X509Certificate ca)
          || ca.getBasicConstraints() < 0
          || ca.getKeyUsage() == null
          || !ca.getKeyUsage()[KEY_CERT_SIGN]) {
        throw new IllegalStateException("pipeline trust store entry is not a CA certificate");
      }
      return ca;
    } catch (KeyStoreException e) {
      throw new IllegalStateException("cannot read the pipeline trust store", e);
    }
  }

  private static String serverAlias(KeyStore store) throws GeneralSecurityException {
    Set<String> keys = new HashSet<>();
    for (String alias : Collections.list(store.aliases())) {
      if (store.isKeyEntry(alias)) {
        keys.add(alias);
      }
    }
    if (keys.size() != 1) {
      throw new IllegalStateException("pipeline key store must hold exactly one private key");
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
   * PKIX validation of client chains against the pipeline trust store; a refused chain is audited
   * (platform event, no tenant) before the handshake fails. The server never acts as a TLS client.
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
      throw new CertificateException("the pipeline listener is never a TLS client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      throw new CertificateException("the pipeline listener is never a TLS client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      throw new CertificateException("the pipeline listener is never a TLS client");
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
      throw new IllegalStateException("the pipeline SSL context is initialised at construction");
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
