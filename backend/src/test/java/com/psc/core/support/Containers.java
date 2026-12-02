package com.psc.core.support;

import java.time.Duration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/** Shared test containers, started once per JVM. Images pinned by digest. */
public final class Containers {

  public static final String ISSUER_ID = "local";

  /** postgres:18 (PostgreSQL 18.7). */
  public static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(
              DockerImageName.parse(
                      "postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328")
                  .asCompatibleSubstituteFor("postgres"))
          .withCopyFileToContainer(
              MountableFile.forClasspathResource("db/init/00-roles.sql"),
              "/docker-entrypoint-initdb.d/00-roles.sql");

  /**
   * ghcr.io/navikt/mock-oauth2-server (MIT), interactive login so tests choose subject and claims.
   */
  public static final GenericContainer<?> OIDC =
      new GenericContainer<>(
              DockerImageName.parse(
                  "ghcr.io/navikt/mock-oauth2-server@sha256:95966a61e512c003daa3c884623665c2bbf04f46f85ce97d7ee659384d804202"))
          .withExposedPorts(8080)
          .withEnv("JSON_CONFIG", "{\"interactiveLogin\":true}")
          .waitingFor(
              Wait.forHttp("/" + ISSUER_ID + "/.well-known/openid-configuration")
                  .withStartupTimeout(Duration.ofMinutes(2)));

  static {
    POSTGRES.start();
    OIDC.start();
  }

  private Containers() {}

  public static String jdbcUrl() {
    return "jdbc:postgresql://"
        + POSTGRES.getHost()
        + ":"
        + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
        + "/psc";
  }

  /** The workforce issuer (platform operators, admin listener) on the same mock IdP. */
  public static final String WORKFORCE_ISSUER_ID = "workforce";

  public static String workforceIssuer() {
    return "http://" + OIDC.getHost() + ":" + OIDC.getMappedPort(8080) + "/" + WORKFORCE_ISSUER_ID;
  }

  public static String issuer() {
    return "http://" + OIDC.getHost() + ":" + OIDC.getMappedPort(8080) + "/" + ISSUER_ID;
  }
}
