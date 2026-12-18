package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.identityaccess.OboToken;
import com.psc.core.support.TestCa;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.net.ssl.SSLException;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP {@link AgentRuntime} (1.6b) against a TLS 1.3 stand-in of the AI service: the wire
 * payloads, Core's client certificate, server verification (CA and host name), timeouts, non-2xx
 * and unreadable answers, no retries, and that the OBO token never reaches a log or a message.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpAgentRuntimeTest {

  /** A canary standing in for a compact JWS; it must appear only in request bodies. */
  static final String TOKEN_VALUE = "eyJhbGciOiJFZERTQSJ9.CanaryOboToken9f3c.c2lnbmF0dXJl";

  /** The token's distinctive middle, present in every form of it a test sends back. */
  static final String CANARY = "CanaryOboToken9f3c";

  static final String THUMBPRINT = "q0Yk7l8mT2xN1oP3rS5uV7wX9yZ_aBcDeFgHiJkLmNA";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  static TestCa internalCa;
  static TestCa otherCa;
  static Path keyStore;
  static Path trustStore;
  static Path dir;

  private final List<AiServiceStub> stubs = new ArrayList<>();
  private final List<HttpAgentRuntime> runtimes = new ArrayList<>();

  /** Test CAs and Core's stores, created once per JVM in a temporary directory. */
  @BeforeAll
  static synchronized void certificates() {
    if (internalCa != null) {
      return;
    }
    try {
      dir = java.nio.file.Files.createTempDirectory("psc-agent-runtime");
      dir.toFile().deleteOnExit();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    internalCa = TestCa.create("PSC Internal Test CA");
    otherCa = TestCa.create("Somebody Else CA");
    keyStore = internalCa.client("CN=psc-core,O=PSC Test").write(dir, "core-client");
    trustStore = internalCa.writeTrustStore(dir, "internal-ca");
  }

  @AfterEach
  void stop() {
    runtimes.forEach(HttpAgentRuntime::close);
    stubs.forEach(AiServiceStub::close);
  }

  static OboToken token() {
    return new OboToken(TOKEN_VALUE, UUID.randomUUID().toString(), Instant.now().plusSeconds(900));
  }

  static HttpAgentRuntime.Settings settings(URI url, Duration requestTimeout) {
    return new HttpAgentRuntime.Settings(
        url,
        keyStore.toString(),
        TestCa.STORE_PASSWORD,
        trustStore.toString(),
        TestCa.STORE_PASSWORD,
        THUMBPRINT,
        Duration.ofSeconds(2),
        requestTimeout);
  }

  private AiServiceStub stub(TestCa.Issued serverIdentity) {
    AiServiceStub stub = new AiServiceStub(serverIdentity, internalCa);
    stubs.add(stub);
    return stub;
  }

  private AiServiceStub stub() {
    return stub(internalCa.server());
  }

  private HttpAgentRuntime runtime(URI url, Duration requestTimeout) {
    HttpAgentRuntime runtime = new HttpAgentRuntime(settings(url, requestTimeout));
    runtimes.add(runtime);
    return runtime;
  }

  private HttpAgentRuntime runtime(AiServiceStub stub) {
    return runtime(stub.url(), Duration.ofSeconds(3));
  }

  private static AgentRuntime.Start start(UUID thread) {
    return new AgentRuntime.Start(
        thread,
        "validation_gaps",
        "1",
        UUID.fromString("00000000-0000-4000-8000-000000000001"),
        Map.of("requirementId", "pci-dss:4.0.1:8.3.6"),
        token());
  }

  // ---------- Success: payload shapes ----------

  @Test
  void startResumeAndCancelSendTheContractPayloadsWithCoresCertificate() {
    AiServiceStub stub = stub();
    HttpAgentRuntime runtime = runtime(stub);
    UUID thread = UUID.randomUUID();

    runtime.start(start(thread));
    runtime.resume(new AgentRuntime.Resume(thread, Map.of("outcome", "approved"), token()));
    runtime.cancel(thread);

    List<AiServiceStub.Received> calls = stub.received();
    assertThat(calls).hasSize(3);
    assertThat(calls)
        .allSatisfy(c -> {
          assertThat(c.method()).isEqualTo("POST");
          assertThat(c.contentType()).isEqualTo("application/json");
          assertThat(c.client()).isEqualTo("CN=psc-core,O=PSC Test");
        });

    assertThat(calls.get(0).path()).isEqualTo("/internal/runs");
    JsonNode started = JSON.readTree(calls.get(0).body());
    assertThat(fieldNames(started))
        .containsExactly(
            "threadId", "graph", "graphVersion", "assessmentVersionId", "input", "token");
    assertThat(started.path("threadId").asString()).isEqualTo(thread.toString());
    assertThat(started.path("graph").asString()).isEqualTo("validation_gaps");
    assertThat(started.path("graphVersion").asString()).isEqualTo("1");
    assertThat(started.path("assessmentVersionId").asString())
        .isEqualTo("00000000-0000-4000-8000-000000000001");
    assertThat(started.path("input").path("requirementId").asString())
        .isEqualTo("pci-dss:4.0.1:8.3.6");
    assertThat(started.path("token").asString()).isEqualTo(TOKEN_VALUE);

    assertThat(calls.get(1).path()).isEqualTo("/internal/runs/" + thread + "/resume");
    JsonNode resumed = JSON.readTree(calls.get(1).body());
    assertThat(fieldNames(resumed)).containsExactly("decision", "token");
    assertThat(resumed.path("decision").path("outcome").asString()).isEqualTo("approved");
    assertThat(resumed.path("token").asString()).isEqualTo(TOKEN_VALUE);

    assertThat(calls.get(2).path()).isEqualTo("/internal/runs/" + thread + "/cancel");
    assertThat(calls.get(2).body()).isEqualTo("{}");

    assertThat(runtime.certificateThumbprint()).isEqualTo(THUMBPRINT);
  }

  @Test
  void twoHundredIsAcceptedAsWellAsTwoHundredAndTwo() {
    AiServiceStub stub = stub();
    stub.answer(r ->
        AiServiceStub.Answer.json(
            200, "{\"threadId\":\"" + AiServiceStub.threadOf(r) + "\",\"status\":\"running\"}"));
    runtime(stub).start(start(UUID.randomUUID()));
    assertThat(stub.received()).hasSize(1);
  }

  // ---------- Failures: every one is AgentRuntimeUnavailable, sent once ----------

  @ParameterizedTest
  @ValueSource(ints = {204, 301, 302, 400, 401, 403, 404, 409, 413, 500, 502, 503})
  void anAnswerOtherThan200Or202IsUnavailableAndNotRetried(int status) {
    AiServiceStub stub = stub();
    stub.answer(r ->
        new AiServiceStub.Answer(
            status,
            "application/json",
            status == 204 ? "" : "{\"threadId\":\"" + AiServiceStub.threadOf(r) + "\"}",
            0));
    HttpAgentRuntime runtime = runtime(stub);
    UUID thread = UUID.randomUUID();

    assertUnavailable(() -> runtime.start(start(thread)), status == 409);
    assertUnavailable(
        () -> runtime.resume(new AgentRuntime.Resume(thread, Map.of(), token())), status == 409);
    assertUnavailable(() -> runtime.cancel(thread), status == 409);
    assertThat(stub.received()).hasSize(3);
  }

  @Test
  void aStartRefusedWith409IsAConflictSentOnceWithoutTheTokenInTheMessage() {
    // 1.5d: the AI service refuses a start for a thread it already knows or cancelled (§5).
    AiServiceStub stub = stub();
    stub.answer(r ->
        AiServiceStub.Answer.json(
            409,
            "{\"threadId\":\"" + AiServiceStub.threadOf(r) + "\",\"code\":\"RUN_CANCELLED\"}"));
    HttpAgentRuntime runtime = runtime(stub);
    assertThatThrownBy(() -> runtime.start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> {
          assertThat(((AgentRuntimeUnavailable) e).conflict()).isTrue();
          assertThat(e.getMessage()).doesNotContain(TOKEN_VALUE);
          assertThat(chain(e)).hasSize(1);
        });
    assertThat(stub.received()).hasSize(1);
  }

  // ---------- Stop (ADR-0003 amendment 2) ----------

  @Test
  void aStopSendsItsSegmentAndReadsOnlyAWellFormed409Code() {
    AiServiceStub stub = stub();
    UUID thread = UUID.randomUUID();
    HttpAgentRuntime runtime = runtime(stub);
    stub.answer(r -> AiServiceStub.Answer.json(202, "{\"threadId\":\"" + thread + "\"}"));
    assertThat(runtime.stop(thread, 3)).isEqualTo(AgentRuntime.StopAnswer.CONFIRMED);
    assertThat(stub.received().get(0).path()).isEqualTo("/internal/runs/" + thread + "/stop");
    assertThat(stub.received().get(0).body()).contains("\"segment\":3");
    stub.answer(r ->
        new AiServiceStub.Answer(409, "application/problem+json", "{\"code\":\"STOPPING\"}", 0));
    assertThat(runtime.stop(thread, 3)).isEqualTo(AgentRuntime.StopAnswer.STOPPING);
    // Another code, a malformed code, a non-JSON body or another media type: unavailable, and
    // the code is not passed on.
    for (AiServiceStub.Answer answer :
        java.util.List.of(
            new AiServiceStub.Answer(
                409, "application/problem+json", "{\"code\":\"RUN_CLOSED\"}", 0),
            new AiServiceStub.Answer(409, "application/problem+json", "{\"code\":\"stopping\"}", 0),
            new AiServiceStub.Answer(409, "application/problem+json", "not json", 0),
            new AiServiceStub.Answer(409, "text/plain", "{\"code\":\"STOPPING\"}", 0))) {
      stub.answer(r -> answer);
      assertThatThrownBy(() -> runtime.stop(thread, 3))
          .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
          .satisfies(e ->
              assertThat(((AgentRuntimeUnavailable) e).code()).isIn((Object) null, "RUN_CLOSED"));
    }
    // A 202 that does not echo the thread is not a confirmation.
    stub.answer(r -> AiServiceStub.Answer.json(202, "{}"));
    assertThatThrownBy(() -> runtime.stop(thread, 3))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
  }

  @Test
  void aResumeRefusedWithPreviousSegmentActiveCarriesTheCode() {
    AiServiceStub stub = stub();
    stub.answer(r ->
        new AiServiceStub.Answer(
            409, "application/problem+json", "{\"code\":\"PREVIOUS_SEGMENT_ACTIVE\"}", 0));
    HttpAgentRuntime runtime = runtime(stub);
    assertThatThrownBy(
            () -> runtime.resume(new AgentRuntime.Resume(UUID.randomUUID(), Map.of(), token())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> {
          assertThat(((AgentRuntimeUnavailable) e).conflict()).isTrue();
          assertThat(((AgentRuntimeUnavailable) e).code()).isEqualTo("PREVIOUS_SEGMENT_ACTIVE");
          assertThat(e.getMessage()).doesNotContain(TOKEN_VALUE);
        });
  }

  @Test
  void aSlowAnswerTimesOutAsUnavailable() {
    AiServiceStub stub = stub();
    stub.answer(r ->
        new AiServiceStub.Answer(
            202, "application/json", "{\"threadId\":\"" + AiServiceStub.threadOf(r) + "\"}", 3000));
    HttpAgentRuntime runtime = runtime(stub.url(), Duration.ofMillis(400));
    long began = System.nanoTime();
    assertThatThrownBy(() -> runtime.start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .hasMessageContaining("timeout")
        .cause()
        .isInstanceOfAny(TimeoutException.class, java.net.http.HttpTimeoutException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(2));
    assertThat(stub.received()).hasSize(1);
  }

  @Test
  void unreadableOrForeignAnswersAreUnavailable() {
    AiServiceStub stub = stub();
    HttpAgentRuntime runtime = runtime(stub);
    List<AiServiceStub.Answer> answers =
        List.of(
            AiServiceStub.Answer.json(202, "not json"),
            AiServiceStub.Answer.json(202, "[]"),
            AiServiceStub.Answer.json(202, "{}"),
            AiServiceStub.Answer.json(202, "{\"threadId\":42}"),
            AiServiceStub.Answer.json(202, "{\"threadId\":\"" + UUID.randomUUID() + "\"}"),
            AiServiceStub.Answer.json(
                202, "{\"threadId\":\"x\",\"pad\":\"" + "a".repeat(5000) + "\"}"),
            new AiServiceStub.Answer(202, "text/plain", "accepted", 0),
            new AiServiceStub.Answer(202, "application/jsonfoo", "{}", 0),
            new AiServiceStub.Answer(202, null, "", 0));
    for (AiServiceStub.Answer answer : answers) {
      stub.answer(r -> answer);
      assertUnavailable(() -> runtime.start(start(UUID.randomUUID())));
    }
    assertThat(stub.received()).hasSize(answers.size());
  }

  @Test
  void anOversizedAnswerIsRefusedEvenWithTheRightThread() {
    AiServiceStub stub = stub();
    stub.answer(r ->
        AiServiceStub.Answer.json(
            202,
            "{\"threadId\":\""
                + AiServiceStub.threadOf(r)
                + "\",\"pad\":\""
                + "a".repeat(HttpAgentRuntime.MAX_RESPONSE)
                + "\"}"));
    assertUnavailable(() -> runtime(stub).start(start(UUID.randomUUID())));
  }

  @Test
  void aServerCertificateFromAnotherCaIsRefusedBeforeAnythingIsSent() {
    AiServiceStub stub = stub(otherCa.server());
    assertThatThrownBy(() -> runtime(stub).start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> assertThat(chain(e)).anyMatch(SSLException.class::isInstance));
    assertThat(stub.received()).isEmpty();
  }

  @Test
  void aServerCertificateForAnotherHostIsRefused() {
    AiServiceStub stub =
        stub(internalCa.leaf("CN=other-host,O=PSC Test", KeyPurposeId.id_kp_serverAuth));
    assertThatThrownBy(() -> runtime(stub).start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> assertThat(chain(e)).anyMatch(SSLException.class::isInstance));
    assertThat(stub.received()).isEmpty();
  }

  @Test
  void aServerCertificateWithoutServerAuthIsRefused() {
    AiServiceStub stub = stub(internalCa.client("CN=localhost"));
    assertUnavailable(() -> runtime(stub).start(start(UUID.randomUUID())));
    assertThat(stub.received()).isEmpty();
  }

  @Test
  void anUnreachableServiceIsUnavailable() {
    AiServiceStub stub = stub();
    URI url = stub.url();
    stub.close();
    HttpAgentRuntime runtime = runtime(url, Duration.ofSeconds(2));
    AgentRuntimeContractTest.assertContract(runtime);
    assertUnavailable(() -> runtime.cancel(UUID.randomUUID()));
  }

  @Test
  void aSlowBodyIsCutOffAtTheOverallDeadline() {
    AiServiceStub stub = stub();
    stub.answer(r ->
        new AiServiceStub.Answer(
            202,
            "application/json",
            "{\"threadId\":\"" + AiServiceStub.threadOf(r) + "\"}",
            0,
            3000));
    HttpAgentRuntime runtime = runtime(stub.url(), Duration.ofMillis(500));
    long began = System.nanoTime();
    assertThatThrownBy(() -> runtime.start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .hasMessageContaining("timeout");
    assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofMillis(2000));
  }

  @Test
  void aServerWithoutTls13IsRefused() {
    AiServiceStub stub = new AiServiceStub(internalCa.server(), internalCa, "TLSv1.2");
    stubs.add(stub);
    assertThatThrownBy(() -> runtime(stub).start(start(UUID.randomUUID())))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> assertThat(chain(e)).anyMatch(SSLException.class::isInstance));
    assertThat(stub.received()).isEmpty();
  }

  @Test
  void aClosedClientStillAnswersWithTheContractException() {
    AiServiceStub stub = stub();
    HttpAgentRuntime runtime = runtime(stub);
    runtime.close();
    assertUnavailable(() -> runtime.start(start(UUID.randomUUID())));
    assertUnavailable(() -> runtime.cancel(UUID.randomUUID()));
  }

  @Test
  void hostNameVerificationCannotBeSwitchedOff() {
    System.setProperty(HttpAgentRuntime.NO_HOSTNAME_CHECK, "true");
    try {
      assertThatThrownBy(() ->
              new HttpAgentRuntime(
                  settings(URI.create("https://localhost:1"), Duration.ofSeconds(1))))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("host name verification");
    } finally {
      System.clearProperty(HttpAgentRuntime.NO_HOSTNAME_CHECK);
    }
  }

  @Test
  void anInterruptedCallerSendsNothing() {
    AiServiceStub stub = stub();
    HttpAgentRuntime runtime = runtime(stub);
    Thread.currentThread().interrupt();
    try {
      assertUnavailable(() -> runtime.start(start(UUID.randomUUID())));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(stub.received()).isEmpty();
  }

  @Test
  void anInterruptedCallerGetsUnavailableAndKeepsItsInterrupt() {
    AiServiceStub stub = stub();
    stub.answer(r -> new AiServiceStub.Answer(202, "application/json", "{}", 3000));
    HttpAgentRuntime runtime = runtime(stub);
    Thread caller = Thread.currentThread();
    Thread.ofVirtual()
        .start(() -> {
          while (stub.received().isEmpty()) {
            Thread.onSpinWait();
          }
          caller.interrupt();
        });
    try {
      assertUnavailable(() -> runtime.start(start(UUID.randomUUID())));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  // ---------- The token stays out of logs and messages ----------

  @Test
  void theTokenNeverAppearsInLogsOrExceptions(CapturedOutput output) {
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(HttpAgentRuntime.class);
    ch.qos.logback.classic.Level before = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      AiServiceStub stub = stub();
      HttpAgentRuntime runtime = runtime(stub.url(), Duration.ofMillis(400));
      UUID thread = UUID.randomUUID();
      runtime.start(start(thread));
      runtime.resume(new AgentRuntime.Resume(thread, Map.of(), token()));
      List<Throwable> failures = new ArrayList<>();
      Consumer<Function<AiServiceStub.Received, AiServiceStub.Answer>> fail =
          script -> {
            stub.answer(script);
            try {
              runtime.start(start(UUID.randomUUID()));
            } catch (AgentRuntimeUnavailable e) {
              failures.add(e);
            }
            try {
              runtime.resume(new AgentRuntime.Resume(UUID.randomUUID(), Map.of(), token()));
            } catch (AgentRuntimeUnavailable e) {
              failures.add(e);
            }
          };
      // The service echoing the request body back must not put the token into a message either.
      fail.accept(r -> AiServiceStub.Answer.json(500, r.body()));
      fail.accept(r -> AiServiceStub.Answer.json(409, r.body()));
      fail.accept(r -> AiServiceStub.Answer.json(400, "{\"token\":\"" + TOKEN_VALUE + "\"}"));
      fail.accept(r -> AiServiceStub.Answer.json(202, "{\"token\":\"" + TOKEN_VALUE + "\""));
      fail.accept(r -> new AiServiceStub.Answer(202, "application/json", "{}", 2000));
      // A 2xx answer that is only the token: the parser error must not carry it (review L2).
      fail.accept(r -> AiServiceStub.Answer.json(202, TOKEN_VALUE.replace(".", "")));

      assertThat(failures).hasSize(12);
      for (Throwable failure : failures) {
        for (Throwable t : chain(failure)) {
          assertThat(String.valueOf(t.getMessage())).doesNotContain(CANARY);
          assertThat(t.toString()).doesNotContain(CANARY);
        }
      }
      assertThat(output.getAll()).contains("AI runtime").doesNotContain(CANARY);
      assertThat(runtime.toString()).doesNotContain(CANARY);
      assertThat(settings(stub.url(), Duration.ofSeconds(1)).toString())
          .doesNotContain(TestCa.STORE_PASSWORD);
    } finally {
      logger.setLevel(before);
    }
  }

  // ---------- Configuration is checked at construction ----------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost:8443",
        "https://localhost:8443/prefix",
        "https://user@localhost:8443",
        "https://localhost:8443?x=1",
        "https://localhost:8443#f",
        "https:///nohost"
      })
  void onlyAPlainHttpsBaseUrlIsAccepted(String url) {
    assertThatThrownBy(() -> HttpAgentRuntime.baseUrl(URI.create(url)))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "abc",
        "q0Yk7l8mT2xN1oP3rS5uV7wX9yZ_aBcDeFgHiJkLmNA=",
        // Non-canonical: the last character carries bits beyond the 32 bytes (review L5).
        "q0Yk7l8mT2xN1oP3rS5uV7wX9yZ_aBcDeFgHiJkLmN-",
        "a/b+cdefghij"
      })
  void theThumbprintMustBeABase64UrlSha256(String value) {
    assertThatThrownBy(() -> HttpAgentRuntime.thumbprint(value))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void storesAndTimeoutsAreChecked() {
    URI url = URI.create("https://localhost:1");
    HttpAgentRuntime.Settings good = settings(url, Duration.ofSeconds(1));
    // Trust store holding a key, key store holding no key, missing stores, bad timeouts.
    List<HttpAgentRuntime.Settings> bad =
        List.of(
            withStores(good, keyStore.toString(), keyStore.toString()),
            withStores(good, trustStore.toString(), trustStore.toString()),
            withStores(good, "", trustStore.toString()),
            withStores(good, keyStore.toString(), ""),
            withStores(good, keyStore.toString(), dir.resolve("missing.p12").toString()),
            new HttpAgentRuntime.Settings(
                url,
                keyStore.toString(),
                TestCa.STORE_PASSWORD,
                otherCa.client("CN=x").write(dir, "x-as-trust").toString(),
                TestCa.STORE_PASSWORD,
                THUMBPRINT,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1)),
            new HttpAgentRuntime.Settings(
                url,
                keyStore.toString(),
                TestCa.STORE_PASSWORD,
                trustStore.toString(),
                TestCa.STORE_PASSWORD,
                THUMBPRINT,
                Duration.ZERO,
                Duration.ofSeconds(1)),
            new HttpAgentRuntime.Settings(
                url,
                keyStore.toString(),
                TestCa.STORE_PASSWORD,
                trustStore.toString(),
                TestCa.STORE_PASSWORD,
                THUMBPRINT,
                Duration.ofSeconds(1),
                Duration.ofMinutes(5)));
    for (HttpAgentRuntime.Settings settings : bad) {
      assertThatThrownBy(() -> new HttpAgentRuntime(settings).close())
          .isInstanceOf(IllegalStateException.class);
    }
    try (HttpAgentRuntime ok = new HttpAgentRuntime(good)) {
      assertThat(ok.certificateThumbprint()).isEqualTo(THUMBPRINT);
    }
  }

  private static HttpAgentRuntime.Settings withStores(
      HttpAgentRuntime.Settings base, String keys, String trust) {
    return new HttpAgentRuntime.Settings(
        base.baseUrl(),
        keys,
        base.keyStorePassword(),
        trust,
        base.trustStorePassword(),
        base.certificateThumbprint(),
        base.connectTimeout(),
        base.requestTimeout());
  }

  // ---------- Helpers ----------

  private static void assertUnavailable(Runnable call) {
    assertThatThrownBy(call::run).isExactlyInstanceOf(AgentRuntimeUnavailable.class);
  }

  private static void assertUnavailable(Runnable call, boolean conflict) {
    assertThatThrownBy(call::run)
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .satisfies(e -> assertThat(((AgentRuntimeUnavailable) e).conflict()).isEqualTo(conflict));
  }

  private static List<Throwable> chain(Throwable top) {
    List<Throwable> all = new ArrayList<>();
    for (Throwable t = top; t != null && !all.contains(t); t = t.getCause()) {
      all.add(t);
    }
    return all;
  }

  private static List<String> fieldNames(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.propertyNames().forEach(names::add);
    return names;
  }
}
