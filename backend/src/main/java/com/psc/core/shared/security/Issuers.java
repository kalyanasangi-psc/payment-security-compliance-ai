package com.psc.core.shared.security;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * One normal form for OIDC issuer URLs (review 1.3c L4, re-review I-a): scheme and host lower-case,
 * default port removed, trailing slashes removed, path percent-decoded and normalised. Used
 * wherever the workforce issuer is compared with another issuer.
 */
public final class Issuers {

  private Issuers() {}

  public static String normalise(String issuer) {
    if (issuer == null) {
      return "";
    }
    try {
      URI uri = new URI(issuer.strip()).normalize();
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
      int port = uri.getPort();
      boolean defaultPort =
          port == -1
              || ("https".equals(scheme) && port == 443)
              || ("http".equals(scheme) && port == 80);
      String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
      return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path;
    } catch (URISyntaxException e) {
      return issuer.strip().toLowerCase(Locale.ROOT);
    }
  }

  public static boolean same(String a, String b) {
    return normalise(a).equals(normalise(b));
  }
}
