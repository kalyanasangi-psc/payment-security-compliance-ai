package com.psc.core.identityaccess.internal.listener;

import com.psc.core.audit.AuditLog;
import com.psc.core.identityaccess.OboCall;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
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
 * The internal tool listener (increment 1.6a, ADR-0018, ADR-0028 §3): a fourth connector in the
 * same process, TLS 1.3 only, that serves {@code /internal/tools/**} and nothing else. The only
 * accepted client is the AI service: a certificate issued directly by the internal CA whose subject
 * equals the configured {@code ai-orchestrator} subject exactly. Each call also carries an OBO
 * token bound to that certificate ({@link ToolSecurityConfig}).
 *
 * <p>Outside the local and test profiles the application refuses to start without the trust store
 * (exactly one CA certificate), the server key store, both store passwords and the subject. In
 * local and test the listener is off unless the trust store is configured.
 */
@Component
public class ToolListener implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

  /** Path prefix served only on the tool listener. */
  public static final String TOOLS = "/internal/tools/";

  /** Audit action of refusals before a call is authenticated. */
  static final String REFUSAL_ACTION = "agentToolAuthentication";

  /** The common name the AI service identity must carry. */
  static final String AI_COMMON_NAME = "ai-orchestrator";

  private static final Logger LOG = LoggerFactory.getLogger(ToolListener.class);
  private static final String CALL_ATTRIBUTE = ToolListener.class.getName() + ".call";

  private final Connector connector;
  private final X500Principal subject;
  private final X500Principal anchor;
  private final RefusalAudit refusals;
  private final CrlRevocation revocation;

  public ToolListener(
      Environment environment,
      ObjectProvider<AuditLog> audit,
      @Value("${psc.tools.port:8083}") int port,
      @Value("${psc.tools.trust-store:}") String trustStore,
      @Value("${psc.tools.trust-store-password:}") String trustStorePassword,
      @Value("${psc.tools.key-store:}") String keyStore,
      @Value("${psc.tools.key-store-password:}") String keyStorePassword,
      @Value("${psc.tools.subject:}") String subject,
      @Value("${psc.tools.crl:}") String crl,
      @Value("${psc.internal-tls.crl-grace:PT1H}") Duration crlGrace,
      @Value("${psc.internal-tls.crl-max-age:P1D}") Duration crlMaxAge) {
    boolean localOrTest = environment.acceptsProfiles(Profiles.of("local | test"));
    this.refusals = new RefusalAudit(audit, System::nanoTime, REFUSAL_ACTION);
    if (trustStore.isBlank()) {
      if (!localOrTest) {
        throw new IllegalStateException(
            "psc.tools.trust-store is required outside the local and test profiles");
      }
      LOG.warn("Tool listener disabled: psc.tools.trust-store is not set (local/test)");
      this.connector = null;
      this.subject = null;
      this.anchor = null;
      this.revocation = null;
      return;
    }
    this.subject = aiSubject(subject);
    if (keyStore.isBlank()) {
      throw new IllegalStateException("psc.tools.key-store is required with a trust store");
    }
    if (!localOrTest && (trustStorePassword.isBlank() || keyStorePassword.isBlank())) {
      throw new IllegalStateException(
          "psc.tools trust-store and key-store passwords are required outside local and test");
    }
    KeyStore trust = MutualTls.load(trustStore, trustStorePassword, "tool");
    X509Certificate ca = MutualTls.trustAnchor(trust, "tool");
    this.anchor = ca.getSubjectX500Principal();
    if (crl.isBlank()) {
      if (!localOrTest) {
        throw new IllegalStateException(
            "psc.tools.crl is required outside the local and test profiles");
      }
      LOG.warn("Tool listener without revocation checks: psc.tools.crl is not set (local/test)");
      this.revocation = null;
    } else {
      this.revocation =
          new CrlRevocation(Path.of(crl), ca, crlGrace, crlMaxAge, Clock.systemUTC(), "tool");
    }
    this.connector =
        MutualTls.connector(
            port,
            trust,
            MutualTls.load(keyStore, keyStorePassword, "tool"),
            keyStorePassword,
            refusals,
            ca,
            "tool");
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

  public boolean isTool(HttpServletRequest request) {
    int local = port();
    return local > 0 && request.getLocalPort() == local;
  }

  /** True for tool paths, matched on the canonical form like admin paths. */
  public static boolean isToolPath(String uri) {
    String path = AdminListener.canonical(uri);
    return path.startsWith(TOOLS) || path.equals(TOOLS.substring(0, TOOLS.length() - 1));
  }

  RefusalAudit refusals() {
    return refusals;
  }

  /** Why a verified leaf is not acceptable (see {@link MutualTls#leafProblem}). */
  Optional<String> leafProblem(X509Certificate leaf) {
    return MutualTls.leafProblem(leaf, anchor, "issuer_not_internal_ca")
        .or(() -> revocation == null ? Optional.empty() : revocation.problem(leaf));
  }

  /** True when the leaf's subject is exactly the configured AI service subject. */
  boolean isAiService(X509Certificate leaf) {
    return subject != null && subject.equals(leaf.getSubjectX500Principal());
  }

  Map<String, String> certificateDetails(X509Certificate leaf) {
    return MutualTls.certificateDetails(leaf, anchor);
  }

  /** RFC 8705 {@code x5t#S256}: base64url (no padding) SHA-256 of the DER certificate. */
  public static String thumbprint(X509Certificate certificate) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("cannot compute a certificate thumbprint", e);
    }
  }

  /** The verified OBO call of a tool request (set by {@link ToolSecurityConfig}). */
  public static Optional<OboCall> call(HttpServletRequest request) {
    return request.getAttribute(CALL_ATTRIBUTE) instanceof OboCall call
        ? Optional.of(call)
        : Optional.empty();
  }

  static void bindCall(HttpServletRequest request, OboCall call) {
    request.setAttribute(CALL_ATTRIBUTE, call);
  }

  /** The configured subject; its common name must be {@code ai-orchestrator}. */
  static X500Principal aiSubject(String subject) {
    if (subject.isBlank()) {
      throw new IllegalStateException("psc.tools.subject is required");
    }
    try {
      X500Principal principal = new X500Principal(subject);
      boolean named = false;
      for (Rdn rdn : new LdapName(principal.getName()).getRdns()) {
        if ("CN".equalsIgnoreCase(rdn.getType())) {
          if (named || !AI_COMMON_NAME.equals(String.valueOf(rdn.getValue()))) {
            throw new IllegalStateException(
                "psc.tools.subject must have the single common name " + AI_COMMON_NAME);
          }
          named = true;
        }
      }
      if (!named) {
        throw new IllegalStateException(
            "psc.tools.subject must have the single common name " + AI_COMMON_NAME);
      }
      return principal;
    } catch (IllegalArgumentException | InvalidNameException e) {
      throw new IllegalStateException("psc.tools.subject is not a distinguished name", e);
    }
  }
}
