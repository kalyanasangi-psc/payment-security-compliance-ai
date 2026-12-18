package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@link AgentRuntime} over HTTPS to the AI orchestration service (1.6b; LLD §5.1,
 * INTERNAL_TOOL_CONTRACTS.md §5): {@code POST /internal/runs}, {@code POST
 * /internal/runs/{threadId}/resume} and {@code POST /internal/runs/{threadId}/cancel}.
 *
 * <p>Transport: TLS 1.3 only, HTTP/1.1, Core's client certificate (a key store with exactly one
 * key), the server verified by PKIX against a trust store of exactly one CA and by host name; no
 * proxy, no redirects, short connect and overall deadlines, responses capped at {@value
 * #MAX_RESPONSE} bytes. Each call is sent once: a start or resume is never retried here (the port's
 * contract), so an answer lost in transit fails the run rather than starting it twice.
 *
 * <p>Every failure (TLS, I/O, timeout, a non-2xx answer, a body that is not the expected JSON, an
 * interrupted caller) is raised as {@link AgentRuntimeUnavailable} with the cause attached. The OBO
 * token is written only into the request body; it never appears in a log line, an exception message
 * or {@link #toString()}.
 */
public final class HttpAgentRuntime implements AgentRuntime, AutoCloseable {

  static final String TLS_PROTOCOL = "TLSv1.3";
  static final int MAX_RESPONSE = 4096;

  private static final Logger LOG = LoggerFactory.getLogger(HttpAgentRuntime.class);
  private static final Pattern THUMBPRINT = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final int KEY_CERT_SIGN = 5;

  /**
   * Kept short although no database connection is held during the call any more (1.5c-2): the
   * customer's request thread still waits for the answer, and a slow AI service must fail fast.
   */
  private static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);

  /** JDK switch that turns off the HTTP client's host name verification; refused (review L3). */
  static final String NO_HOSTNAME_CHECK = "jdk.internal.httpclient.disableHostnameVerification";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Validated settings; {@link #toString()} never prints a password. */
  record Settings(
      URI baseUrl,
      String keyStore,
      String keyStorePassword,
      String trustStore,
      String trustStorePassword,
      String certificateThumbprint,
      Duration connectTimeout,
      Duration requestTimeout) {

    @Override
    public String toString() {
      return "Settings[baseUrl=" + baseUrl + ", passwords=redacted]";
    }
  }

  private final URI baseUrl;
  private final String thumbprint;
  private final Duration requestTimeout;
  private final HttpClient client;

  HttpAgentRuntime(Settings settings) {
    this(settings, context(settings));
  }

  HttpAgentRuntime(Settings settings, SSLContext context) {
    if (System.getProperty(NO_HOSTNAME_CHECK) != null) {
      throw new IllegalStateException(
          NO_HOSTNAME_CHECK + " is set: the AI runtime client requires host name verification");
    }
    this.baseUrl = baseUrl(settings.baseUrl());
    this.thumbprint = thumbprint(settings.certificateThumbprint());
    this.requestTimeout = timeout(settings.requestTimeout(), "request-timeout");
    SSLParameters parameters = new SSLParameters();
    parameters.setProtocols(new String[] {TLS_PROTOCOL});
    // The JDK client sets HTTPS endpoint identification itself on every connection (host name
    // verification, RFC 2818/6125) unless NO_HOSTNAME_CHECK is set, which the constructor refuses.
    this.client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .sslContext(context)
            .sslParameters(parameters)
            .connectTimeout(timeout(settings.connectTimeout(), "connect-timeout"))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();
  }

  // ---------- Configuration ----------

  /**
   * The base URL: {@code https}, a host, no user info, query or fragment, and no path beyond {@code
   * /} (the runtime API paths are fixed).
   */
  static URI baseUrl(URI url) {
    if (url == null
        || !"https".equals(url.getScheme())
        || url.getHost() == null
        || url.getRawUserInfo() != null
        || url.getRawQuery() != null
        || url.getRawFragment() != null
        || !(url.getRawPath() == null
            || url.getRawPath().isEmpty()
            || "/".equals(url.getRawPath()))) {
      throw new IllegalStateException(
          "psc.agent-runtime.url must be an https URL with a host and no path, query or user info");
    }
    return URI.create("https://" + url.getRawAuthority());
  }

  /** RFC 8705 {@code x5t#S256}: base64url without padding of a SHA-256 digest (32 bytes). */
  static String thumbprint(String value) {
    if (value == null
        || !THUMBPRINT.matcher(value).matches()
        || Base64.getUrlDecoder().decode(value).length != 32
        || !Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(Base64.getUrlDecoder().decode(value))
            .equals(value)) {
      throw new IllegalStateException(
          "psc.agent-runtime.certificate-thumbprint must be the base64url SHA-256 thumbprint of"
              + " the AI service client certificate");
    }
    return value;
  }

  private static Duration timeout(Duration value, String name) {
    if (value == null || value.isNegative() || value.isZero() || value.compareTo(MAX_TIMEOUT) > 0) {
      throw new IllegalStateException(
          "psc.agent-runtime." + name + " must be positive and at most " + MAX_TIMEOUT);
    }
    return value;
  }

  /** Core's client key (exactly one) and the internal CA (exactly one certificate), TLS 1.3. */
  static SSLContext context(Settings settings) {
    KeyStore keys = load(settings.keyStore(), settings.keyStorePassword(), "key");
    KeyStore trust = load(settings.trustStore(), settings.trustStorePassword(), "trust");
    try {
      requireOneKey(keys);
      requireOneCa(trust);
      KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
      kmf.init(keys, password(settings.keyStorePassword()));
      TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
      tmf.init(trust);
      SSLContext context = SSLContext.getInstance(TLS_PROTOCOL);
      context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("cannot configure the AI runtime client's TLS", e);
    }
  }

  private static KeyStore load(String file, String password, String kind) {
    if (file == null || file.isBlank()) {
      throw new IllegalStateException("psc.agent-runtime." + kind + "-store is required");
    }
    try (InputStream in = Files.newInputStream(Path.of(file))) {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(in, password(password));
      return store;
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException("cannot load the AI runtime client's " + kind + " store", e);
    }
  }

  private static char[] password(String password) {
    return password == null || password.isEmpty() ? null : password.toCharArray();
  }

  private static void requireOneKey(KeyStore store) throws KeyStoreException {
    int keys = 0;
    for (String alias : Collections.list(store.aliases())) {
      if (store.isKeyEntry(alias)) {
        keys++;
      }
    }
    if (keys != 1) {
      throw new IllegalStateException(
          "the AI runtime client's key store must hold exactly one private key");
    }
  }

  private static void requireOneCa(KeyStore store) throws KeyStoreException {
    List<String> aliases = Collections.list(store.aliases());
    if (aliases.size() != 1
        || !store.isCertificateEntry(aliases.get(0))
        || !(store.getCertificate(aliases.get(0)) instanceof X509Certificate ca)
        || ca.getBasicConstraints() < 0
        || ca.getKeyUsage() == null
        || !ca.getKeyUsage()[KEY_CERT_SIGN]) {
      throw new IllegalStateException(
          "the AI runtime client's trust store must hold exactly one CA certificate and no keys");
    }
  }

  // ---------- The port ----------

  @Override
  public String certificateThumbprint() {
    return thumbprint;
  }

  @Override
  public void start(Start start) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("threadId", start.threadId().toString());
    body.put("graph", start.graph());
    body.put("graphVersion", start.graphVersion());
    body.put("assessmentVersionId", start.assessmentVersionId().toString());
    body.put("input", start.input());
    body.put("token", start.token().value());
    call("start", start.threadId(), "/internal/runs", body);
  }

  @Override
  public void resume(Resume resume) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("decision", resume.decision());
    body.put("token", resume.token().value());
    call("resume", resume.threadId(), "/internal/runs/" + resume.threadId() + "/resume", body);
  }

  @Override
  public void cancel(UUID threadId) {
    call("cancel", threadId, "/internal/runs/" + threadId + "/cancel", Map.of());
  }

  @Override
  public StopAnswer stop(UUID threadId, int segment) {
    try {
      call("stop", threadId, "/internal/runs/" + threadId + "/stop", Map.of("segment", segment));
      return StopAnswer.CONFIRMED;
    } catch (AgentRuntimeUnavailable e) {
      if (e.conflict() && "STOPPING".equals(e.code())) {
        return StopAnswer.STOPPING;
      }
      throw e;
    }
  }

  @Override
  public void close() {
    client.close();
  }

  @Override
  public String toString() {
    return "HttpAgentRuntime[" + baseUrl + "]";
  }

  /**
   * Sends one request and checks the answer: 200 or 202 with a JSON object whose {@code threadId}
   * is the run's thread. Anything else is {@link AgentRuntimeUnavailable}.
   */
  private void call(String operation, UUID threadId, String path, Map<String, Object> body) {
    if (Thread.currentThread().isInterrupted()) {
      // Never send a request whose answer the caller cannot wait for (review M1).
      throw failed(operation, threadId, "interrupted", new InterruptedException("before sending"));
    }
    try {
      send(operation, threadId, path, body);
    } catch (IllegalStateException
        | IllegalArgumentException
        | java.io.UncheckedIOException
        | SecurityException e) {
      // What else the JDK client throws (closed client; a cancelled future is an
      // IllegalStateException) keeps the contract.
      throw failed(operation, threadId, e.getClass().getSimpleName(), e);
    }
  }

  private void send(String operation, UUID threadId, String path, Map<String, Object> body) {
    byte[] payload;
    try {
      payload = JSON.writeValueAsBytes(body);
    } catch (JacksonException e) {
      // Not attached: the request carries the token.
      throw failed(operation, threadId, "unserialisable request", null);
    }
    HttpRequest request =
        HttpRequest.newBuilder(baseUrl.resolve(path))
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build();
    CompletableFuture<HttpResponse<byte[]>> pending =
        client.sendAsync(request, info -> new Capped(MAX_RESPONSE));
    HttpResponse<byte[]> response;
    try {
      // The client's own timeout ends at the response headers; this bounds the body as well.
      response = pending.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw failed(operation, threadId, "timeout", e);
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw failed(operation, threadId, "interrupted", e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() == null ? e : e.getCause();
      String reason =
          cause instanceof java.net.http.HttpTimeoutException
              ? "timeout"
              : cause.getClass().getSimpleName();
      throw failed(operation, threadId, reason, cause);
    }
    int status = response.statusCode();
    if (status == 409) {
      // The thread is already known or was cancelled before this request arrived (§5): refused,
      // and never retried. Logged with identifiers only.
      String code = problemCode(response);
      if ("STOPPING".equals(code)) {
        // Expected every 2 minutes while an old worker finishes (ADR-0003 amendment 2).
        LOG.debug("AI runtime {} pending for thread {}: STOPPING", operation, threadId);
      } else {
        LOG.warn(
            "AI runtime {} refused for thread {}: status 409 {}",
            operation,
            threadId,
            code == null ? "-" : code);
      }
      throw AgentRuntimeUnavailable.conflict(
          "AI runtime " + operation + " refused: status 409", code);
    }
    if (status != 200 && status != 202) {
      throw failed(operation, threadId, "status " + status, null);
    }
    checkAnswer(operation, threadId, response);
    LOG.debug("AI runtime {} accepted for thread {}", operation, threadId);
  }

  /**
   * The {@code code} of a problem+json 409 answer (bounded body), only when it is a well-formed
   * code; null otherwise. Nothing else of the body is read or logged (ADR-0003 amendment 2).
   */
  private static String problemCode(HttpResponse<byte[]> response) {
    String type = response.headers().firstValue("Content-Type").orElse("");
    String media = type.split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
    if (!"application/problem+json".equals(media) && !"application/json".equals(media)) {
      return null;
    }
    try {
      JsonNode answer = JSON.readTree(new String(response.body(), StandardCharsets.UTF_8));
      String code =
          answer != null && answer.path("code").isString() ? answer.path("code").asString() : null;
      return code != null && code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : null;
    } catch (JacksonException e) {
      return null;
    }
  }

  private void checkAnswer(String operation, UUID threadId, HttpResponse<byte[]> response) {
    String type = response.headers().firstValue("Content-Type").orElse("");
    if (!"application/json"
        .equals(type.split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT))) {
      throw failed(operation, threadId, "unexpected content type", null);
    }
    JsonNode answer;
    try {
      answer = JSON.readTree(new String(response.body(), StandardCharsets.UTF_8));
    } catch (JacksonException e) {
      // Not attached as the cause: parser messages quote the answer's text (review L2).
      throw failed(operation, threadId, "unreadable answer", null);
    }
    if (answer == null
        || !answer.isObject()
        || !answer.path("threadId").isString()
        || !threadId.toString().equals(answer.path("threadId").asString())) {
      throw failed(operation, threadId, "answer for another thread or malformed", null);
    }
  }

  /** Logs identifiers and the reason only (never the body or the token) and wraps the cause. */
  private static AgentRuntimeUnavailable failed(
      String operation, UUID threadId, String reason, Throwable cause) {
    LOG.warn("AI runtime {} failed for thread {}: {}", operation, threadId, reason);
    String message = "AI runtime " + operation + " failed: " + reason;
    return cause == null
        ? new AgentRuntimeUnavailable(message)
        : new AgentRuntimeUnavailable(message, cause);
  }

  /** Collects at most {@code max} bytes of a response body; a longer body fails the call. */
  private static final class Capped implements HttpResponse.BodySubscriber<byte[]> {

    private final int max;
    private final List<ByteBuffer> parts = new ArrayList<>();
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private Flow.Subscription subscription;
    private int size;

    Capped(int max) {
      this.max = max;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
      this.subscription = value;
      value.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      for (ByteBuffer item : items) {
        size += item.remaining();
        if (size > max) {
          subscription.cancel();
          result.completeExceptionally(new IOException("response larger than " + max + " bytes"));
          return;
        }
        parts.add(item);
      }
    }

    @Override
    public void onError(Throwable error) {
      result.completeExceptionally(error);
    }

    @Override
    public void onComplete() {
      byte[] all = new byte[size];
      int at = 0;
      for (ByteBuffer part : parts) {
        int length = part.remaining();
        part.get(all, at, length);
        at += length;
      }
      result.complete(all);
    }
  }
}
