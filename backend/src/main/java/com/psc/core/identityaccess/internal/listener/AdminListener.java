package com.psc.core.identityaccess.internal.listener;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * The admin listener (ADR-0034 §1): a second HTTP connector in the same process. A request belongs
 * to the admin listener when it arrived on this connector's port; the ALB maps the admin hostname
 * to it in 1.7.
 */
@Component
public class AdminListener implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

  /** Path prefixes served only on the admin listener. */
  public static final String ADMIN_API = "/api/v1/admin/";

  public static final String ADMIN_AUTH = "/api/v1/admin-auth/";

  private final Connector connector;

  public AdminListener(@Value("${psc.admin.port:8081}") int port) {
    this.connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
    this.connector.setPort(port);
  }

  @Override
  public void customize(TomcatServletWebServerFactory factory) {
    AdminListener.bindLike(factory, connector);
    factory.addAdditionalConnectors(connector);
  }

  /**
   * Every listener uses {@code server.address}, so a loopback-only Core has no open second port.
   */
  static void bindLike(TomcatServletWebServerFactory factory, Connector connector) {
    if (factory.getAddress() != null) {
      connector.setProperty("address", factory.getAddress().getHostAddress());
    }
  }

  /** The bound port (resolved after start-up; tests use port 0). */
  public int port() {
    return connector.getLocalPort();
  }

  public boolean isAdmin(HttpServletRequest request) {
    int local = port();
    return local > 0 && request.getLocalPort() == local;
  }

  /**
   * True for admin paths, matched on the canonical form of the raw URI: path parameters removed,
   * percent-decoded, repeated slashes collapsed, lower-case. Encoded or case variants of an admin
   * path therefore count as admin paths and stay on the admin listener (review 1.3c L1).
   */
  public static boolean isAdminPath(String uri) {
    String path = canonical(uri);
    String api = ADMIN_API.substring(0, ADMIN_API.length() - 1);
    String auth = ADMIN_AUTH.substring(0, ADMIN_AUTH.length() - 1);
    return path.startsWith(ADMIN_API)
        || path.startsWith(ADMIN_AUTH)
        || path.equals(api)
        || path.equals(auth);
  }

  static String canonical(String uri) {
    String path = uri.replaceAll(";[^/]*", "");
    try {
      path = org.springframework.web.util.UriUtils.decode(path, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      // Malformed escapes: match on the undecoded form (Tomcat rejects such requests anyway).
    }
    return path.replaceAll("/{2,}", "/").toLowerCase(Locale.ROOT);
  }
}
