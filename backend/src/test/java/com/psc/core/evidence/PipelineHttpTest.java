package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.identityaccess.internal.listener.PipelineListener;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.TestCa;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/** One application context with the pipeline listener, and its callers with their certificates. */
abstract class PipelineHttpTest extends IntegrationTest {

  static final String SCANNER = "CN=psc-scanner,OU=pipeline,O=PSC Test";
  static final String PARSER = "CN=psc-parser,OU=pipeline,O=PSC Test";
  static final String DLP = "CN=psc-dlp,OU=pipeline,O=PSC Test";
  static final String TESTER = "CN=psc-tester,OU=pipeline,O=PSC Test";
  static final String CHECK_IMAGE = "sha256:" + "ab".repeat(32);
  static final String COLLECTOR = "CN=psc-collector,OU=pipeline,O=PSC Test";
  static final String PRACTICE_GITHUB = "http://127.0.0.1:8091";
  static final String SWEEPER = "CN=psc-sweeper,OU=pipeline,O=PSC Test";

  static final TestCa CA = TestCa.create("psc-test-pipeline-ca");
  static final TestCa ROGUE = TestCa.create("psc-test-rogue-ca");
  // A scanner certificate revoked in the pipeline CA's CRL (1.7 L4).
  static final TestCa.Issued REVOKED_SCANNER = CA.client(SCANNER);
  static final Path STORES = stores();
  // The practice website, as far as Core sees it: the files that prove control.
  static final Map<String, com.sun.net.httpserver.HttpHandler> PRACTICE_SITE =
      new java.util.concurrent.ConcurrentHashMap<>();
  static final int PRACTICE_PORT = practiceSite();

  @DynamicPropertySource
  static void pipeline(DynamicPropertyRegistry registry) {
    registry.add("psc.pipeline.port", () -> "0");
    registry.add("psc.pipeline.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.pipeline.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.key-store", () -> STORES.resolve("server.p12").toString());
    registry.add("psc.pipeline.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.subjects.scanner", () -> SCANNER);
    registry.add("psc.pipeline.subjects.parser", () -> PARSER);
    registry.add("psc.pipeline.subjects.dlp", () -> DLP);
    registry.add("psc.pipeline.subjects.sweeper", () -> SWEEPER);
    registry.add("psc.pipeline.subjects.collector", () -> COLLECTOR);
    registry.add("psc.pipeline.subjects.tester", () -> TESTER);
    registry.add("psc.testing.check-image", () -> CHECK_IMAGE);
    registry.add("psc.testing.zap-loaded", () -> "true");
    registry.add("psc.collection.practice.github", () -> PRACTICE_GITHUB);
    registry.add("psc.testing.practice-port", () -> Integer.toString(PRACTICE_PORT));
    registry.add("psc.pipeline.crl", () -> STORES.resolve("pipeline.crl").toString());
  }

  private static int practiceSite() {
    try {
      var server =
          com.sun.net.httpserver.HttpServer.create(
              new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
      server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
      server.createContext(
          "/",
          exchange -> {
            var page = PRACTICE_SITE.get(exchange.getRequestURI().getPath());
            if (page == null) {
              exchange.sendResponseHeaders(404, -1);
              exchange.close();
            } else {
              page.handle(exchange);
            }
          });
      server.start();
      return server.getAddress().getPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static com.sun.net.httpserver.HttpHandler page(int status, String body) {
    return exchange -> {
      byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length);
      try (var out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    };
  }

  static Path stores() {
    try {
      Path dir = Files.createTempDirectory("psc-pipeline-tls");
      CA.writeTrustStore(dir, "trust");
      CA.server().write(dir, "server");
      java.time.Instant now = java.time.Instant.now();
      CA.writeCrl(
          dir.resolve("pipeline.crl"),
          now.minusSeconds(60),
          now.plus(Duration.ofDays(1)),
          1,
          REVOKED_SCANNER.chain()[0]);
      return dir;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Value("${local.server.port}")
  int port;

  @Autowired PipelineListener listener;

  /** An HTTPS client of the pipeline listener presenting one certificate (or none). */
  final class Caller {
    private final HttpClient http;

    Caller(TestCa.Issued certificate) {
      this.http =
          HttpClient.newBuilder()
              .version(HttpClient.Version.HTTP_1_1)
              .sslContext(TestCa.clientContext(certificate, CA))
              .connectTimeout(Duration.ofSeconds(10))
              .build();
    }

    HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
      return http.send(
          HttpRequest.newBuilder(URI.create("https://localhost:" + listener.port() + path))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(json))
              .build(),
          HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> get(String path) throws IOException, InterruptedException {
      return http.send(
          HttpRequest.newBuilder(URI.create("https://localhost:" + listener.port() + path))
              .GET()
              .build(),
          HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> report(UUID uploadId, String stage, Map<String, Object> body)
        throws IOException, InterruptedException {
      return post(
          "/internal/evidence/uploads/" + uploadId + "/" + stage,
          Passkey.json().writeValueAsString(body));
    }
  }

  static JsonNode status(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    return Json.read(response.body());
  }

  static Map<String, Object> body(Object... pairs) {
    Map<String, Object> body = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      body.put((String) pairs[i], pairs[i + 1]);
    }
    return body;
  }
}
