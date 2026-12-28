package com.psc.core.shared.persistence;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The emergency password of the business database, which AWS makes, changes and keeps (ADR-0024 rev
 * 6). Only the role of the setup job may read it, and every reading raises an alarm.
 */
final class MasterPassword {

  /** Reads the password once; tests put their own here. */
  @FunctionalInterface
  interface Source {
    String read(String secretArn, String region) throws IOException;
  }

  static final String SECRET = "PSC_DB_MASTER_SECRET_ARN";

  /** The name that AWS gives the secrets of its databases; no other secret is asked for. */
  private static final Pattern ARN =
      Pattern.compile(
          "arn:aws:secretsmanager:(?<region>[a-z0-9-]+):\\d{12}:secret:rds!db-[0-9a-f-]{36}-\\w{6}");

  private MasterPassword() {}

  static String secretArn(Map<String, String> env, AwsDatabase database) {
    String arn = AwsWorkload.required(env, SECRET);
    Matcher m = ARN.matcher(arn);
    if (!m.matches() || !m.group("region").equals(database.region())) {
      throw new IllegalArgumentException(
          SECRET + " must be the secret that AWS keeps for a database in the same region");
    }
    return arn;
  }

  /** {@code endpoint} is null except in tests. */
  static Source from(AwsCredentialsProvider credentials, URI endpoint) {
    return (arn, region) -> {
      var builder =
          SecretsManagerClient.builder()
              .region(Region.of(region))
              .credentialsProvider(credentials)
              .httpClientBuilder(
                  UrlConnectionHttpClient.builder()
                      .connectionTimeout(Duration.ofSeconds(5))
                      .socketTimeout(Duration.ofSeconds(10)))
              .overrideConfiguration(c ->
                  c.apiCallAttemptTimeout(Duration.ofSeconds(10))
                      .apiCallTimeout(Duration.ofSeconds(40))
                      .retryStrategy(RetryMode.STANDARD)
                      .defaultProfileFile(ProfileFile.aggregator().build()));
      if (endpoint != null) {
        builder.endpointOverride(endpoint);
      }
      try (SecretsManagerClient client = builder.build()) {
        return password(client.getSecretValue(r -> r.secretId(arn)).secretString());
      } catch (SdkException e) {
        throw new IOException("the emergency password could not be read", e);
      }
    };
  }

  /** Never puts the text into an error: it holds the password. */
  static String password(String secret) throws IOException {
    JsonNode body;
    try {
      body = JsonMapper.builder().build().readTree(secret == null ? "" : secret);
    } catch (JacksonException e) {
      body = null;
    }
    if (body == null
        || !DatabaseRoles.MASTER.equals(body.path("username").asString(""))
        || body.path("password").asString("").isEmpty()) {
      throw new IOException("the secret does not hold the password of " + DatabaseRoles.MASTER);
    }
    return body.path("password").asString("");
  }
}
