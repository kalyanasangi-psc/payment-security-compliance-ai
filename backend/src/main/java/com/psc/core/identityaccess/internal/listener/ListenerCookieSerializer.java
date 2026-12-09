package com.psc.core.identityaccess.internal.listener;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * Two session stores and two session cookies (ADR-0034 §2, review 1.3c M1): {@code
 * __Host-psc-session} on the customer listener and {@code __Host-psc-admin} on the admin listener,
 * each HttpOnly, Secure, SameSite=Strict, Path=/. A cookie of one listener is never read on the
 * other.
 */
@Configuration(proxyBeanMethods = false)
class ListenerCookieSerializer {

  static final String CUSTOMER = "__Host-psc-session";
  static final String ADMIN = "__Host-psc-admin";

  /**
   * Spring Session's own filter serves only the customer port (the admin port has its own store and
   * cookie, {@link AdminSessionFilter}).
   */
  @Bean
  CookieSerializer cookieSerializer() {
    return cookie(CUSTOMER);
  }

  static DefaultCookieSerializer cookie(String name) {
    DefaultCookieSerializer serializer = new DefaultCookieSerializer();
    serializer.setCookieName(name);
    serializer.setUseHttpOnlyCookie(true);
    serializer.setUseSecureCookie(true);
    serializer.setSameSite("Strict");
    serializer.setCookiePath("/");
    serializer.setUseBase64Encoding(true);
    return serializer;
  }
}
