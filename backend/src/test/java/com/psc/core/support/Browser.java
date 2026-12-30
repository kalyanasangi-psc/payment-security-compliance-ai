package com.psc.core.support;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal browser for tests: no automatic redirects, a hand-kept cookie jar (the JDK cookie handler
 * would drop {@code Secure} cookies over plain HTTP) and raw access to Set-Cookie headers.
 */
public final class Browser {

  private final HttpClient http =
      HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
  private final String base;
  private final Map<String, String> cookies = new LinkedHashMap<>();
  private String csrf;

  private final String authPrefix;

  public Browser(int port) {
    this(port, "/api/v1/auth/");
  }

  private Browser(int port, String authPrefix) {
    this.base = "http://localhost:" + port;
    this.authPrefix = authPrefix;
  }

  /** A browser for the admin listener: workforce sign-in and CSRF under {@code /admin-auth}. */
  public static Browser admin(int adminPort) {
    return new Browser(adminPort, "/api/v1/admin-auth/");
  }

  public Map<String, String> cookies() {
    return cookies;
  }

  public Optional<String> session() {
    return Optional.ofNullable(cookies.get("__Host-psc-session"));
  }

  /** Signs in through the mock IdP with the given subject and claims (JSON object). */
  public HttpResponse<String> login(String subject, String claimsJson) {
    return callback(authorize(subject, claimsJson));
  }

  /** Starts sign-in and returns the Location of {@code GET /auth/login} (the IdP URL). */
  public String startLogin() {
    HttpResponse<String> start = get(authPrefix + "login");
    if (start.statusCode() != 302) {
      throw new IllegalStateException("login did not redirect: " + start.statusCode());
    }
    return start.headers().firstValue("Location").orElseThrow();
  }

  /** Starts sign-in and completes the IdP step; returns the callback URL (not yet called). */
  public String authorize(String subject, String claimsJson) {
    String authorize = startLogin();
    HttpResponse<String> idp =
        send(
            HttpRequest.newBuilder(URI.create(authorize))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(subject, StandardCharsets.UTF_8)
                            + "&claims="
                            + URLEncoder.encode(claimsJson, StandardCharsets.UTF_8)))
                .build(),
            false);
    return idp.headers().firstValue("Location").orElseThrow();
  }

  /** Calls the Core callback URL returned by the IdP. */
  public HttpResponse<String> callback(String callbackUrl) {
    HttpResponse<String> done =
        send(HttpRequest.newBuilder(URI.create(callbackUrl)).GET().build(), true);
    csrf = null;
    return done;
  }

  public HttpResponse<String> get(String path) {
    return send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), true);
  }

  /** A file, byte for byte. */
  public HttpResponse<byte[]> download(String path) {
    return send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        true,
        HttpResponse.BodyHandlers.ofByteArray());
  }

  /** POST with the CSRF header and a fresh Idempotency-Key. */
  public HttpResponse<String> post(String path, String json) {
    return post(path, json, UUID.randomUUID(), true);
  }

  public HttpResponse<String> post(String path, String json, UUID key, boolean withCsrf) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", key.toString())
            .POST(HttpRequest.BodyPublishers.ofString(json));
    if (withCsrf) {
      builder.header("X-CSRF-Token", csrfToken());
    }
    return send(builder.build(), true);
  }

  /** POST with CSRF, the given Idempotency-Key and extra headers (a client's retry). */
  public HttpResponse<String> post(
      String path, String json, UUID key, Map<String, String> headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", key.toString())
            .header("X-CSRF-Token", csrfToken())
            .POST(HttpRequest.BodyPublishers.ofString(json));
    headers.forEach(builder::header);
    return send(builder.build(), true);
  }

  /** POST with CSRF, a fresh Idempotency-Key and extra headers. */
  public HttpResponse<String> post(String path, String json, Map<String, String> headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("X-CSRF-Token", csrfToken())
            .POST(HttpRequest.BodyPublishers.ofString(json));
    headers.forEach(builder::header);
    return send(builder.build(), true);
  }

  /** PUT with CSRF. */
  public HttpResponse<String> put(String path, String json) {
    return put(path, json, Map.of());
  }

  /** PUT with CSRF and extra headers. */
  public HttpResponse<String> put(String path, String json, Map<String, String> headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-Token", csrfToken())
            .PUT(HttpRequest.BodyPublishers.ofString(json));
    headers.forEach(builder::header);
    return send(builder.build(), true);
  }

  /** PATCH with CSRF and If-Match. */
  public HttpResponse<String> patch(String path, String json, String ifMatch) {
    return send(
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("X-CSRF-Token", csrfToken())
            .header("If-Match", ifMatch)
            .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
            .build(),
        true);
  }

  /** DELETE with CSRF and extra headers. */
  public HttpResponse<String> delete(String path, Map<String, String> headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("X-CSRF-Token", csrfToken())
            .DELETE();
    headers.forEach(builder::header);
    return send(builder.build(), true);
  }

  public HttpResponse<String> delete(String path) {
    return send(
        HttpRequest.newBuilder(URI.create(base + path))
            .header("X-CSRF-Token", csrfToken())
            .DELETE()
            .build(),
        true);
  }

  /** Fetches (and caches) the session's CSRF token. */
  public String csrfToken() {
    if (csrf == null) {
      HttpResponse<String> response = get(authPrefix + "csrf");
      if (response.statusCode() != 200) {
        return "none";
      }
      csrf = Json.read(response.body()).path("token").asString();
    }
    return csrf;
  }

  public void forgetCsrf() {
    csrf = null;
  }

  private HttpResponse<String> send(HttpRequest request, boolean ours) {
    return send(request, ours, HttpResponse.BodyHandlers.ofString());
  }

  private <T> HttpResponse<T> send(
      HttpRequest request, boolean ours, HttpResponse.BodyHandler<T> body) {
    HttpRequest withCookies = request;
    String cookieHeader;
    // Concurrency tests share one browser across threads.
    synchronized (cookies) {
      cookieHeader =
          cookies.isEmpty()
              ? null
              : String.join(
                  "; ",
                  cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
    }
    if (ours && cookieHeader != null) {
      withCookies =
          HttpRequest.newBuilder(request, (name, value) -> true)
              .header("Cookie", cookieHeader)
              .build();
    }
    try {
      HttpResponse<T> response = http.send(withCookies, body);
      if (ours) {
        remember(response.headers().allValues("Set-Cookie"));
      }
      return response;
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void remember(List<String> setCookies) {
    synchronized (cookies) {
      rememberLocked(setCookies);
    }
  }

  private void rememberLocked(List<String> setCookies) {
    for (String header : setCookies) {
      String pair = header.split(";", 2)[0];
      int eq = pair.indexOf('=');
      String name = pair.substring(0, eq).trim();
      String value = pair.substring(eq + 1).trim();
      boolean expired = value.isEmpty() || header.toLowerCase().contains("max-age=0");
      if (expired) {
        cookies.remove(name);
      } else {
        cookies.put(name, value);
      }
    }
  }
}
