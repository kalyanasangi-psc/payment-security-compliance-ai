package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.CA;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.TestCa;
import com.psc.pack.crypto.P256;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.test.context.DynamicPropertyRegistry;
import tools.jackson.databind.JsonNode;

/**
 * The Python AI service ({@code psc_ai_orchestrator.server}, test profile, fake model, in-memory
 * checkpoints) as a subprocess of a Java end-to-end test, started with {@code uv run --frozen}.
 *
 * <p>Both ports are reserved up front and the AI client certificate's thumbprint is known from the
 * certificate, so Core can be configured before the service runs and the service started inside a
 * test, once the test data (and the ids a fake-model script needs) exist. Credentials of the
 * machine are not passed to the subprocess; generated keys are deleted on {@link #close()}.
 */
final class AiServiceProcess implements AutoCloseable {

  static final String CORE_SUBJECT = "CN=psc-core,O=PSC Test";

  private static final Path AI_PROJECT = PackFixtures.REPO.resolve("ai-orchestrator");
  private static final Duration READY_TIMEOUT = Duration.ofMinutes(3);

  final Path dir;
  final int toolPort;
  final int port;
  final String thumbprint;
  final Path coreKeyStore;

  private final KeyPair oboKeys = P256.generate();
  private final Path ca;
  private final TestCa.Pem server;
  private final TestCa.Pem client;
  private final List<String> out = Collections.synchronizedList(new ArrayList<>());
  private Process process;
  // PostgreSQL checkpoints (ADR-0003 amendment 2, R3): set once by useCheckpointDatabase(), then
  // every start uses the same database and KEK, so a restarted service resumes the old threads.
  private List<String> checkpointArgs = List.of();

  /** Certificates and reserved ports; nothing runs yet. */
  AiServiceProcess() {
    try {
      dir = Files.createTempDirectory("psc-e2e-ai");
      Path pem = Files.createDirectories(dir.resolve("pem"));
      ca = CA.writeCertificatePem(pem, "ca");
      server = CA.server().writePem(pem, "ai-server");
      client = AI.writePem(pem, "ai-client");
      coreKeyStore = CA.client(CORE_SUBJECT).write(dir, "core-client");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    toolPort = freePort();
    port = freePort();
    thumbprint = AgentToolSupport.thumbprint(AI);
  }

  /** {@code https://localhost:<port>}, for {@code psc.agent-runtime.url}. */
  String url() {
    return "https://localhost:" + port;
  }

  /**
   * From now on the service keeps its checkpoints in a {@code psc_checkpoints} database of the test
   * PostgreSQL (role with DML only, schema applied as an administrator), encrypted under one KEK
   * file that every start reuses. Secrets are random, written 0600 under {@link #dir} and deleted
   * on {@link #close()}.
   */
  void useCheckpointDatabase() throws IOException, InterruptedException {
    var postgres = com.psc.core.support.Containers.POSTGRES;
    Path secrets = Files.createDirectories(dir.resolve("checkpoints"));
    Path admin = privateFile(secrets.resolve("admin-password"), postgres.getPassword());
    Path role =
        privateFile(
            secrets.resolve("role-password"), java.util.HexFormat.of().formatHex(randomBytes(24)));
    Path kek = secrets.resolve("kek");
    String host = postgres.getHost();
    String dbPort =
        String.valueOf(
            postgres.getMappedPort(
                org.testcontainers.postgresql.PostgreSQLContainer.POSTGRESQL_PORT));
    try {
      run(
          List.of(
              uv(),
              "run",
              "--frozen",
              "--project",
              AI_PROJECT.toString(),
              "python",
              "-I",
              "-m",
              "psc_ai_orchestrator.testing",
              "init-checkpoints",
              "--host",
              host,
              "--port",
              dbPort,
              "--admin-user",
              postgres.getUsername(),
              "--admin-password-file",
              admin.toString(),
              "--admin-database",
              postgres.getDatabaseName(),
              "--role-password-file",
              role.toString()));
      run(
          List.of(
              uv(),
              "run",
              "--frozen",
              "--project",
              AI_PROJECT.toString(),
              "python",
              "-I",
              "-m",
              "psc_ai_orchestrator.testing",
              "write-kek",
              "--out",
              kek.toString()));
    } finally {
      Files.deleteIfExists(admin);
    }
    checkpointArgs =
        List.of(
            "--checkpoint-host",
            host,
            "--checkpoint-port",
            dbPort,
            "--checkpoint-password-file",
            role.toString(),
            "--checkpoint-kek-file",
            kek.toString());
  }

  private static byte[] randomBytes(int n) {
    byte[] bytes = new byte[n];
    new java.security.SecureRandom().nextBytes(bytes);
    return bytes;
  }

  private static Path privateFile(Path path, String value) throws IOException {
    // Created 0600 before anything is written; the AI service refuses any other mode anyway.
    Files.createFile(
        path,
        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
    Files.writeString(path, value);
    return path;
  }

  /**
   * Starts the service with the fake model in {@code mode} and the given script (JSON), and waits
   * for its readiness line.
   */
  void start(String mode, String script) throws IOException, InterruptedException {
    start(mode, script, oboKeys.getPublic());
  }

  /** As {@link #start(String, String)}, with {@code trusted} as Core's token verification key. */
  void start(String mode, String script, PublicKey trusted)
      throws IOException, InterruptedException {
    Path scriptFile = Files.writeString(dir.resolve("fake-script.json"), script);
    Path config = dir.resolve("ai.toml");
    List<String> write =
        new ArrayList<>(
            List.of(
                uv(),
                "run",
                "--frozen",
                "--project",
                AI_PROJECT.toString(),
                "python",
                "-I",
                "-m",
                "psc_ai_orchestrator.testing",
                "write-config",
                "--out",
                config.toString(),
                "--ca",
                ca.toString(),
                "--server-cert",
                server.certificate().toString(),
                "--server-key",
                server.key().toString(),
                "--client-cert",
                client.certificate().toString(),
                "--client-key",
                client.key().toString(),
                "--core-subject",
                CORE_SUBJECT,
                "--core-host",
                "localhost",
                "--core-port",
                String.valueOf(toolPort),
                "--port",
                String.valueOf(port),
                "--obo-public-key",
                oboPublicKey(trusted).toString(),
                "--ready-file",
                dir.resolve("ai.ready.json").toString(),
                "--fake-mode",
                mode,
                "--fake-script",
                scriptFile.toString()));
    write.addAll(checkpointArgs);
    run(write);

    process =
        withoutCredentials(
                new ProcessBuilder(
                    uv(),
                    "run",
                    "--frozen",
                    "--project",
                    AI_PROJECT.toString(),
                    "python",
                    "-I",
                    "-m",
                    "psc_ai_orchestrator.server",
                    "--config",
                    config.toString()))
            .directory(dir.toFile())
            .redirectError(dir.resolve("ai.err").toFile())
            .start();
    Process started = process;
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(() -> {
              started.descendants().forEach(ProcessHandle::destroyForcibly);
              started.destroyForcibly();
            }));
    CompletableFuture<JsonNode> ready = new CompletableFuture<>();
    Thread reader =
        new Thread(
            () -> {
              try (BufferedReader lines =
                  new BufferedReader(
                      new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                  out.add(line);
                  if (line.startsWith("PSC_AI_READY ")) {
                    ready.complete(Json.read(line.substring("PSC_AI_READY ".length())));
                  }
                }
                ready.completeExceptionally(new IOException("the AI service ended"));
              } catch (IOException e) {
                ready.completeExceptionally(e);
              }
            },
            "ai-service-stdout");
    reader.setDaemon(true);
    reader.start();
    JsonNode readiness;
    try {
      readiness = ready.get(READY_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (ExecutionException | TimeoutException e) {
      throw new AssertionError("the AI service did not become ready:\n" + output(), e);
    }
    assertThat(readiness.path("port").asInt()).as(output()).isEqualTo(port);
    // The service reports the thumbprint of the client certificate Core binds tokens to.
    assertThat(readiness.path("clientCertificateThumbprint").asString()).isEqualTo(thumbprint);
  }

  /** Core's token signing key for this test; the service gets its public part. */
  void registerOboKeys(DynamicPropertyRegistry registry) {
    registry.add("psc.obo.key-id", () -> "e2e-obo-1");
    registry.add("psc.obo.private-key", () -> P256.encodePrivate(oboKeys.getPrivate()));
    registry.add("psc.obo.public-key", () -> P256.encodePublic(oboKeys.getPublic()));
  }

  private Path oboPublicKey(PublicKey key) throws IOException {
    return Files.writeString(
        dir.resolve("core-obo.pem"),
        "-----BEGIN PUBLIC KEY-----\n"
            + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(key.getEncoded())
            + "\n-----END PUBLIC KEY-----\n");
  }

  /** The service's stdout and stderr, for failure messages. */
  String output() {
    StringBuilder text = new StringBuilder(String.join("\n", out));
    try {
      Path err = dir.resolve("ai.err");
      if (Files.exists(err)) {
        text.append('\n').append(Files.readString(err));
      }
    } catch (IOException e) {
      text.append("\n(stderr unreadable)");
    }
    return text.toString();
  }

  /** Stops the service and deletes the keys. */
  @Override
  public void close() {
    stop();
    try (var paths = Files.walk(dir)) {
      paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException e) {
      // Best effort: test-only material under the system temporary directory.
    }
  }

  /**
   * Stops the {@code uv} parent and the Python server it started (a kill is not forwarded); the
   * service can be started again on the same port.
   */
  void stop() {
    if (process != null) {
      process.descendants().forEach(ProcessHandle::destroy);
      process.destroy();
      try {
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
          process.descendants().forEach(ProcessHandle::destroyForcibly);
          process.destroyForcibly();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
      }
      process = null;
      out.clear();
    }
  }

  /**
   * Kills the service at once (SIGKILL to the Python server and the {@code uv} parent): no
   * shutdown, no answer to requests in flight (gate 21 worker kill).
   */
  void kill() throws InterruptedException {
    if (process != null) {
      process.descendants().forEach(ProcessHandle::destroyForcibly);
      process.destroyForcibly();
      process.waitFor(10, TimeUnit.SECONDS);
      process = null;
      out.clear();
    }
  }

  private void run(List<String> command) throws IOException, InterruptedException {
    Path log = Files.createTempFile(dir, "cmd", ".log");
    Process p =
        withoutCredentials(new ProcessBuilder(command))
            .directory(dir.toFile())
            .redirectOutput(log.toFile())
            .redirectErrorStream(true)
            .start();
    if (!p.waitFor(READY_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new AssertionError("timed out: " + command);
    }
    assertThat(p.exitValue()).as("%s%n%s", command, Files.readString(log)).isZero();
  }

  /**
   * Only the fake model is used: cloud, database, package-index and other credentials are not
   * passed on (by name; the checkpoint database's own secrets are files under {@link #dir}).
   */
  private static ProcessBuilder withoutCredentials(ProcessBuilder builder) {
    builder
        .environment()
        .keySet()
        .removeIf(name ->
            name.matches(
                "(?i).*(AWS|AZURE|GOOGLE|TOKEN|SECRET|PASSWORD|PASSFILE|CREDENTIAL|API_KEY"
                    + "|DATABASE_URL).*|(?i)PG.*|(?i)UV_INDEX.*|(?i).*_PAT"));
    return builder;
  }

  /**
   * A free loopback port. Reserved before the process that binds it starts, so another process can
   * take it in between (a possible flake, recorded in INTERNAL_TOOL_CONTRACTS.md §5).
   */
  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The {@code uv} executable: on PATH or in a usual install location; required, not skipped. */
  private static String uv() {
    List<Path> candidates = new ArrayList<>();
    for (String d : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
      if (!d.isBlank()) {
        candidates.add(Path.of(d, "uv"));
      }
    }
    String home = System.getProperty("user.home");
    candidates.add(Path.of(home, ".local", "bin", "uv"));
    candidates.add(Path.of(home, ".cargo", "bin", "uv"));
    candidates.add(Path.of("/opt/homebrew/bin/uv"));
    candidates.add(Path.of("/usr/local/bin/uv"));
    return candidates.stream()
        .filter(Files::isExecutable)
        .findFirst()
        .map(Path::toString)
        .orElseThrow(() -> new AssertionError("uv is required for the AI end-to-end tests"));
  }
}
