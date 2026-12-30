package com.psc.core.identityaccess.internal.listener;

import com.psc.core.audit.AuditLog;
import com.psc.core.shared.security.PipelineIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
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
 * <p>The TLS setup (trust and key stores, TLS 1.3 connector, auditing trust manager) is shared with
 * the internal tool listener through {@link MutualTls}.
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
 * (exactly one CA certificate), the server key store, both store passwords and all four subjects.
 * In local and test the listener is off unless the trust store is configured.
 */
@Component
public class PipelineListener implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

  /** Path prefix served only on the pipeline listener. */
  public static final String INTERNAL = "/internal/";

  private static final Logger LOG = LoggerFactory.getLogger(PipelineListener.class);
  private static final String IDENTITY_ATTRIBUTE = PipelineListener.class.getName() + ".identity";

  private final Connector connector;
  private final Map<PipelineIdentity, X500Principal> subjects;
  private final X500Principal anchor;
  private final RefusalAudit refusals;
  private final CrlRevocation revocation;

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
      @Value("${psc.pipeline.subjects.dlp:}") String dlp,
      @Value("${psc.pipeline.subjects.sweeper:}") String sweeper,
      @Value("${psc.pipeline.subjects.collector:}") String collector,
      @Value("${psc.pipeline.subjects.tester:}") String tester,
      @Value("${psc.pipeline.crl:}") String crl,
      @Value("${psc.internal-tls.crl-grace:PT1H}") Duration crlGrace,
      @Value("${psc.internal-tls.crl-max-age:P1D}") Duration crlMaxAge) {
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
      this.revocation = null;
      return;
    }
    this.subjects = subjects(scanner, parser, dlp, sweeper, collector, tester);
    if (keyStore.isBlank()) {
      throw new IllegalStateException("psc.pipeline.key-store is required with a trust store");
    }
    // A password-less PKCS12 store skips its integrity check (review 1.5c L6).
    if (!localOrTest && (trustStorePassword.isBlank() || keyStorePassword.isBlank())) {
      throw new IllegalStateException(
          "psc.pipeline trust-store and key-store passwords are required outside local and test");
    }
    KeyStore trust = load(trustStore, trustStorePassword);
    X509Certificate ca = MutualTls.trustAnchor(trust, "pipeline");
    this.anchor = ca.getSubjectX500Principal();
    if (crl.isBlank()) {
      if (!localOrTest) {
        throw new IllegalStateException(
            "psc.pipeline.crl is required outside the local and test profiles");
      }
      LOG.warn(
          "Pipeline listener without revocation checks: psc.pipeline.crl is not set (local/test)");
      this.revocation = null;
    } else {
      this.revocation =
          new CrlRevocation(Path.of(crl), ca, crlGrace, crlMaxAge, Clock.systemUTC(), "pipeline");
    }
    this.connector =
        MutualTls.connector(
            port,
            trust,
            load(keyStore, keyStorePassword),
            keyStorePassword,
            refusals,
            ca,
            "pipeline");
  }

  @Override
  public void customize(TomcatServletWebServerFactory factory) {
    if (connector != null) {
      AdminListener.bindLike(factory, connector);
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
    return MutualTls.leafProblem(leaf, anchor, "issuer_not_pipeline_ca")
        .or(() -> revocation == null ? Optional.empty() : revocation.problem(leaf));
  }

  /** Audit details of a presented certificate: fingerprint, issuer only when it is our CA. */
  Map<String, String> certificateDetails(X509Certificate leaf) {
    return MutualTls.certificateDetails(leaf, anchor);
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

  // ---------- Configuration ----------

  private static Map<PipelineIdentity, X500Principal> subjects(
      String scanner, String parser, String dlp, String sweeper, String collector, String tester) {
    Map<PipelineIdentity, X500Principal> result = new EnumMap<>(PipelineIdentity.class);
    result.put(PipelineIdentity.SCANNER, principal("scanner", scanner));
    result.put(PipelineIdentity.PARSER, principal("parser", parser));
    result.put(PipelineIdentity.DLP, principal("dlp", dlp));
    result.put(PipelineIdentity.SWEEPER, principal("sweeper", sweeper));
    result.put(PipelineIdentity.COLLECTOR, principal("collector", collector));
    result.put(PipelineIdentity.TESTER, principal("tester", tester));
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
    return MutualTls.load(file, password, "pipeline");
  }
}
