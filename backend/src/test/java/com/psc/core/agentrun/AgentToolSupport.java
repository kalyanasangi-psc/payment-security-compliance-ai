package com.psc.core.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Error;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.TestCa;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Shared fixtures of the agent tool API tests: the internal CA, AI certificates, a tool client. */
final class AgentToolSupport {

  static final String AI_SUBJECT = "CN=ai-orchestrator,OU=ai,O=PSC Test";
  static final TestCa CA = TestCa.create("psc-test-internal-ca");
  static final TestCa.Issued AI = CA.client(AI_SUBJECT);
  static final TestCa.Issued AI_OTHER_KEY = CA.client(AI_SUBJECT);
  static final TestCa.Issued STRANGER = CA.client("CN=psc-stranger,OU=ai,O=PSC Test");
  // The AI subject on a certificate the internal CA's CRL revokes (1.7 L4).
  static final TestCa.Issued REVOKED_AI = CA.client(AI_SUBJECT);
  static final Path STORES = stores();

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final JsonNode CONTRACT =
      JSON.readTree(new File("../documentation/architecture/api/agent-tools.json"));
  private static final SchemaRegistry REGISTRY =
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

  private AgentToolSupport() {}

  private static Path stores() {
    try {
      Path dir = Files.createTempDirectory("psc-tools-tls");
      CA.writeTrustStore(dir, "trust");
      CA.server().write(dir, "server");
      java.time.Instant now = java.time.Instant.now();
      CA.writeCrl(
          dir.resolve("tools.crl"),
          now.minusSeconds(60),
          now.plus(java.time.Duration.ofDays(1)),
          1,
          REVOKED_AI.chain()[0]);
      return dir;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String thumbprint(TestCa.Issued issued) {
    return ToolListener.thumbprint(issued.chain()[0]);
  }

  /** An HTTPS client of the tool listener presenting one certificate. */
  static final class ToolClient {
    private final HttpClient http;
    private final int port;

    ToolClient(TestCa.Issued certificate, int port) {
      this.port = port;
      this.http =
          HttpClient.newBuilder()
              .version(HttpClient.Version.HTTP_1_1)
              .sslContext(TestCa.clientContext(certificate, CA))
              .connectTimeout(Duration.ofSeconds(10))
              .build();
    }

    HttpResponse<String> call(String tool, String token, String thread, String key, String body) {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(
                  URI.create("https://localhost:" + port + "/internal/tools/" + tool))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body));
      if (token != null) {
        builder.header("Authorization", "Bearer " + token);
      }
      if (thread != null) {
        builder.header("X-Run-Thread-Id", thread);
      }
      if (key != null) {
        builder.header("Idempotency-Key", key);
      }
      try {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    /** A call whose body is sent chunked (no Content-Length). */
    HttpResponse<String> callChunked(
        String tool, String token, String thread, String key, String body) {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(
                  URI.create("https://localhost:" + port + "/internal/tools/" + tool))
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.fromPublisher(
                      HttpRequest.BodyPublishers.ofString(body)));
      if (token != null) {
        builder.header("Authorization", "Bearer " + token);
      }
      if (thread != null) {
        builder.header("X-Run-Thread-Id", thread);
      }
      if (key != null) {
        builder.header("Idempotency-Key", key);
      }
      try {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    HttpResponse<String> get(String path) {
      try {
        return http.send(
            HttpRequest.newBuilder(URI.create("https://localhost:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  /** A started run as the AI service sees it. */
  record StartedRun(UUID runId, String threadId, String token) {}

  static StartedRun start(
      com.psc.core.agentrun.internal.RecordingAgentRuntime runtime,
      Actor by,
      String assessmentId,
      String graph,
      String requirementId) {
    String body =
        requirementId == null
            ? "{\"graph\":\"" + graph + "\"}"
            : "{\"graph\":\"" + graph + "\",\"requirementId\":\"" + requirementId + "\"}";
    HttpResponse<String> response =
        by.browser().post("/api/v1/assessments/" + assessmentId + "/agent-runs", body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    UUID runId = UUID.fromString(Json.read(response.body()).path("runId").asString());
    String thread = Fixtures.text("SELECT thread_id::text FROM psc.agent_run WHERE id = ?", runId);
    String token = runtime.started(UUID.fromString(thread)).orElseThrow().token().value();
    return new StartedRun(runId, thread, token);
  }

  static void cancelIfActive(Actor by, String assessmentId, UUID runId) {
    String status = Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", runId);
    if ("running".equals(status) || "interrupted".equals(status)) {
      HttpResponse<String> r =
          by.browser()
              .post(
                  "/api/v1/assessments/" + assessmentId + "/agent-runs/" + runId + "/cancel", "{}");
      assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }
  }

  /** Moves a new assessment to scoping (profile confirmed by the product owner). */
  static void toScoping(AssessmentWorld world, String assessmentId) {
    AssessmentWorld.move(world.manager, assessmentId, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            assessmentId);
    assertThat(AssessmentWorld.decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    AssessmentWorld.move(world.manager, assessmentId, "scoping");
  }

  /** Validates a tool's {@code data} against its output schema in agent-tools.json. */
  static void assertOutput(String tool, JsonNode data) {
    for (JsonNode t : CONTRACT.path("tools")) {
      if (tool.equals(t.path("name").asString())) {
        List<Error> errors = REGISTRY.getSchema(t.path("outputSchema")).validate(data);
        assertThat(errors).as("%s output %s", tool, data).isEmpty();
        return;
      }
    }
    throw new AssertionError("no tool " + tool);
  }

  /** The judgement of the one testing procedure a requirement of the sample pack has. */
  static java.util.List<Map<String, Object>> procedures(
      String requirementId, String result, UUID evidence) {
    return java.util.List.of(
        map(
            "procedureId",
            requirementId + ".a",
            "result",
            result,
            "evidenceIds",
            java.util.List.of(evidence.toString()),
            "reason",
            "The record says so"));
  }

  static String json(Object value) {
    return JSON.writeValueAsString(value);
  }

  static Map<String, Object> map(Object... pairs) {
    Map<String, Object> body = new java.util.LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      body.put((String) pairs[i], pairs[i + 1]);
    }
    return body;
  }
}
