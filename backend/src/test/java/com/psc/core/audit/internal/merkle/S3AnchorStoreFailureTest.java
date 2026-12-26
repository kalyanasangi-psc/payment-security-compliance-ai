package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.s3.S3Client;

/** Answers the emulator never gives, from a small server that also records each request. */
class S3AnchorStoreFailureTest {

  private static final String KEY = AnchorStore.key("platform", 1);
  private static final S3AnchorStore.Limits SHORT =
      new S3AnchorStore.Limits(
          Duration.ofSeconds(1), Duration.ofMillis(700), Duration.ofSeconds(4));

  /** {@code declared} is the announced length, -1 for the real one; {@code delay} in ms. */
  private record Answer(
      int status, String body, Map<String, String> headers, long declared, long delay) {}

  private record Seen(String method, String query, Headers headers, byte[] body) {}

  private final Deque<Answer> answers = new ArrayDeque<>();
  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private S3Client client;
  private S3AnchorStore store;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Answer a;
            synchronized (answers) {
              seen.add(
                  new Seen(
                      exchange.getRequestMethod(),
                      exchange.getRequestURI().getQuery(),
                      exchange.getRequestHeaders(),
                      body));
              // The last answer repeats, so retries always meet one.
              a = answers.size() > 1 ? answers.poll() : answers.peek();
            }
            if (a.delay() > 0) {
              Thread.sleep(a.delay());
            }
            byte[] out = a.body().getBytes(StandardCharsets.UTF_8);
            a.headers().forEach(exchange.getResponseHeaders()::set);
            exchange.sendResponseHeaders(
                a.status(), a.declared() >= 0 ? a.declared() : out.length == 0 ? -1 : out.length);
            exchange.getResponseBody().write(out);
            // Headers and content leave even when the announced length is never reached.
            exchange.getResponseBody().flush();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    server.start();
    client =
        S3AnchorStore.client(
            AnchorBuckets.REGION,
            AnchorBuckets.ANYONE,
            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
            SHORT);
    store = AnchorBuckets.batcher(client, "psc-anchors");
  }

  @AfterEach
  void stop() {
    client.close();
    server.stop(0);
  }

  private void answer(Answer... next) {
    answers.addAll(Arrays.asList(next));
  }

  private static Answer ok(String body) {
    return new Answer(200, body, Map.of(), -1, 0);
  }

  private static Answer error(int status, String code) {
    return new Answer(
        status,
        "<?xml version=\"1.0\"?><Error><Code>" + code + "</Code><Message>m</Message></Error>",
        Map.of("Content-Type", "application/xml"),
        -1,
        0);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void everyWriteIsCreateOnlyWithChecksumAndOwnerAndNothingElse() throws Exception {
    answer(ok(""));
    assertThat(store.putIfAbsent(KEY, bytes("abc"))).isEqualTo(AnchorStore.Put.CREATED);
    assertThat(seen).hasSize(1);
    Seen put = seen.getFirst();
    assertThat(put.method()).isEqualTo("PUT");
    assertThat(put.query()).as("one single upload").isNull();
    assertThat(put.body()).isEqualTo(bytes("abc"));
    assertThat(put.headers().getFirst("If-None-Match")).isEqualTo("*");
    assertThat(put.headers().getFirst("x-amz-expected-bucket-owner"))
        .isEqualTo(AnchorBuckets.OWNER);
    assertThat(put.headers().getFirst("x-amz-checksum-sha256"))
        .isEqualTo(
            Base64.getEncoder()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes("abc"))));
    assertThat(put.headers().getFirst("Authorization"))
        .as("the conditions are signed")
        .contains("if-none-match", "x-amz-checksum-sha256", "x-amz-expected-bucket-owner");
    assertThat(put.headers().keySet())
        .noneMatch(h ->
            h.toLowerCase(java.util.Locale.ROOT)
                .matches("x-amz-(object-lock|acl|grant|tagging|storage|server-side).*"));
  }

  @Test
  void readsAndListsNameTheOwnerToo() throws IOException {
    answer(
        ok("x"),
        ok("x"),
        ok("<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>"));
    store.get(KEY);
    store.exists(KEY);
    store.keys();
    assertThat(seen).hasSize(3);
    assertThat(seen)
        .allMatch(
            s -> AnchorBuckets.OWNER.equals(s.headers().getFirst("x-amz-expected-bucket-owner")));
  }

  @ParameterizedTest
  @CsvSource({
    "403,AccessDenied",
    "404,NoSuchBucket",
    "404,SomethingElse",
    "400,BadRequest",
    "500,InternalError",
    "503,SlowDown"
  })
  void onlyNoSuchKeyMeansAbsent(int status, String code) {
    answer(error(status, code));
    assertThatThrownBy(() -> store.exists(KEY)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> store.get(KEY)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> store.keys()).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> store.putIfAbsent(KEY, bytes("a")))
        .isInstanceOf(IOException.class)
        .hasMessageContaining(Integer.toString(status));
  }

  @Test
  void aNotFoundWithoutAReasonIsNotAbsent() {
    answer(new Answer(404, "", Map.of(), -1, 0));
    assertThatThrownBy(() -> store.exists(KEY)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> store.get(KEY)).isInstanceOf(IOException.class);
  }

  @Test
  void aHiddenObjectCountsAsExisting() throws IOException {
    Answer gone = error(404, "NoSuchKey");
    answer(gone, new Answer(404, gone.body(), Map.of("x-amz-delete-marker", "true"), -1, 0));
    assertThat(store.exists(KEY)).isFalse();
    assertThat(store.exists(KEY)).isTrue();
  }

  @Test
  void aConflictIsTriedAgainAtMostThreeTimes() throws IOException {
    Answer conflict = error(409, "ConditionalRequestConflict");
    answer(conflict, conflict, ok(""));
    assertThat(store.putIfAbsent(KEY, bytes("a"))).isEqualTo(AnchorStore.Put.CREATED);
    assertThat(seen).hasSize(3).allMatch(s -> "*".equals(s.headers().getFirst("If-None-Match")));
    seen.clear();
    answers.clear();
    answer(conflict);
    assertThatThrownBy(() -> store.putIfAbsent(KEY, bytes("a"))).isInstanceOf(IOException.class);
    assertThat(seen).hasSize(3);
  }

  @Test
  void aWriteThatSucceededBeforeItsAnswerWasLostIsRecognised() throws IOException {
    answer(error(500, "InternalError"), error(412, "PreconditionFailed"), ok("a"));
    assertThat(store.putIfAbsent(KEY, bytes("a"))).isEqualTo(AnchorStore.Put.EXISTS_SAME);
  }

  @Test
  void anExistingAnchorThatCannotBeReadIsAnError() {
    answer(error(412, "PreconditionFailed"), error(404, "NoSuchKey"));
    assertThatThrownBy(() -> store.putIfAbsent(KEY, bytes("a"))).isInstanceOf(IOException.class);
  }

  @Test
  void aServerThatDoesNotAnswerIsAnError() {
    answer(new Answer(200, "x", Map.of(), -1, 2_000));
    long start = System.nanoTime();
    assertThatThrownBy(() -> store.exists(KEY)).isInstanceOf(IOException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
  }

  @Test
  void aShortenedObjectIsAnError() {
    answer(new Answer(200, "half", Map.of(), 8, 0));
    assertThatThrownBy(() -> store.get(KEY)).isInstanceOf(IOException.class);
  }

  @Test
  void anOversizedObjectIsRefusedUnreadButExists() throws IOException {
    answer(new Answer(200, "x", Map.of(), S3AnchorStore.MAX_BYTES + 1L, 0));
    assertThatThrownBy(() -> store.get(KEY))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("too large");
    assertThat(store.exists(KEY)).isTrue();
    Answer oversized = answers.peek();
    answers.clear();
    answer(error(412, "PreconditionFailed"), oversized);
    assertThat(store.putIfAbsent(KEY, bytes("a"))).isEqualTo(AnchorStore.Put.EXISTS_DIFFERENT);
    int before = seen.size();
    assertThatThrownBy(() -> store.putIfAbsent(KEY, new byte[S3AnchorStore.MAX_BYTES + 1]))
        .isInstanceOf(IOException.class);
    assertThat(seen).as("nothing was sent").hasSize(before);
  }

  @ParameterizedTest
  @CsvSource({
    "<IsTruncated>true</IsTruncated>",
    "''",
    "<IsTruncated>true</IsTruncated><NextContinuationToken>same</NextContinuationToken>"
  })
  void aListThatBreaksOffIsAnError(String content) {
    answer(ok("<ListBucketResult>" + content + "</ListBucketResult>"));
    assertThatThrownBy(() -> store.keys()).isInstanceOf(IOException.class);
  }

  @Test
  void anObjectWithoutANewestVersionIsReported() throws IOException {
    answer(
        ok(
            "<ListVersionsResult><IsTruncated>false</IsTruncated><Version><Key>"
                + KEY
                + "</Key><VersionId>1</VersionId><IsLatest>false</IsLatest></Version>"
                + "</ListVersionsResult>"));
    S3AnchorStore verifier = AnchorBuckets.verifier(client, "psc-anchors", "COMPLIANCE", 1);
    assertThat(verifier.keys()).isEmpty();
    assertThat(verifier.weaknesses())
        .containsExactly(new AnchorStore.Weakness(KEY, "ANCHOR_VERSIONED"));
  }

  /** S3 allows names that XML cannot carry; one of them must not make every list unreadable. */
  @Test
  void listsAskForEncodedNames() throws IOException {
    answer(
        ok(
            "<ListBucketResult><IsTruncated>false</IsTruncated><EncodingType>url</EncodingType>"
                + "<Contents><Key>a%01b</Key></Contents></ListBucketResult>"),
        ok(
            "<ListVersionsResult><IsTruncated>false</IsTruncated><EncodingType>url</EncodingType>"
                + "<Version><Key>a%01b</Key><IsLatest>true</IsLatest></Version>"
                + "<DeleteMarker><Key>chains/tenant%3Ax</Key><IsLatest>true</IsLatest></DeleteMarker>"
                + "</ListVersionsResult>"));
    assertThat(store.keys()).containsExactly("a\u0001b");
    S3AnchorStore verifier = AnchorBuckets.verifier(client, "psc-anchors", "COMPLIANCE", 1);
    assertThat(verifier.keys()).containsExactly("a\u0001b");
    answers.clear();
    answer(ok(""));
    assertThat(verifier.weaknesses())
        .contains(new AnchorStore.Weakness("chains/tenant:x", "ANCHOR_VERSIONED"));
    assertThat(seen)
        .filteredOn(s -> "GET".equals(s.method()))
        .hasSize(2)
        .allMatch(s -> s.query().contains("encoding-type=url"));
  }

  @ParameterizedTest
  @CsvSource({
    "<IsTruncated>true</IsTruncated>",
    "''",
    "<IsTruncated>true</IsTruncated><NextKeyMarker>k</NextKeyMarker>"
  })
  void aListOfVersionsThatBreaksOffIsAnError(String content) {
    answer(ok("<ListVersionsResult>" + content + "</ListVersionsResult>"));
    S3AnchorStore verifier = AnchorBuckets.verifier(client, "psc-anchors", "COMPLIANCE", 1);
    assertThatThrownBy(verifier::keys).isInstanceOf(IOException.class);
  }
}
