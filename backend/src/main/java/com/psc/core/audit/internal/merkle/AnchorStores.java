package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider;
import software.amazon.awssdk.regions.Region;

/**
 * Opens the anchor store named by a command's settings (ADR-0017 amendment 5): {@code
 * PSC_AUDIT_ANCHOR_STORE} is {@code local} with {@code PSC_AUDIT_ANCHOR_DIR}, or {@code s3} with
 * {@code PSC_AUDIT_ANCHOR_BUCKET}, {@code PSC_AUDIT_ANCHOR_REGION} and {@code
 * PSC_AUDIT_ANCHOR_OWNER} (the account that must own the bucket). The verifier also needs {@code
 * PSC_AUDIT_ANCHOR_LOCK_MODE} and {@code PSC_AUDIT_ANCHOR_LOCK_DAYS} for S3. Missing, wrong or
 * contradictory settings are refused. Credentials come only from the workload's own role.
 */
final class AnchorStores {

  /** How a command opens its store; tests put the emulator here. */
  @FunctionalInterface
  interface Opener {
    AnchorStore open(Map<String, String> env) throws IOException;
  }

  static final String STORE = "PSC_AUDIT_ANCHOR_STORE";
  static final String DIR = "PSC_AUDIT_ANCHOR_DIR";
  static final String BUCKET = "PSC_AUDIT_ANCHOR_BUCKET";
  static final String REGION = "PSC_AUDIT_ANCHOR_REGION";
  static final String OWNER = "PSC_AUDIT_ANCHOR_OWNER";
  static final String LOCK_MODE = "PSC_AUDIT_ANCHOR_LOCK_MODE";
  static final String LOCK_DAYS = "PSC_AUDIT_ANCHOR_LOCK_DAYS";

  private static final Pattern PROXY = Pattern.compile("(?i)(http|https|all)_proxy");

  /** The only parameters a database address may bring: none can replace the user or a setting. */
  private static final Pattern DATABASE =
      Pattern.compile(
          "jdbc:postgresql://[^?&\\s]+(\\?(ssl|sslmode|sslrootcert)=[^&\\s]*"
              + "(&(ssl|sslmode|sslrootcert)=[^&\\s]*)*)?");

  private static final Set<String> POD_IDENTITY =
      Set.of("http://169.254.170.23/v1/credentials", "http://[fd00:ec2::23]/v1/credentials");

  private AnchorStores() {}

  static AnchorStore forBatcher(Map<String, String> env) throws IOException {
    return isS3(env) ? s3(env, false, credentials(), null) : local(env);
  }

  static AnchorStore forVerifier(Map<String, String> env) throws IOException {
    return isS3(env) ? s3(env, true, credentials(), null) : local(env);
  }

  /** Whether the settings name S3; anything but {@code local} or {@code s3} is refused. */
  static boolean isS3(Map<String, String> env) {
    return switch (required(env, STORE)) {
      case "s3" -> true;
      case "local" -> false;
      default -> throw new IllegalArgumentException(STORE + " must be local or s3");
    };
  }

  private static AnchorStore local(Map<String, String> env) throws IOException {
    refuse(env, List.of(BUCKET, REGION, OWNER, LOCK_MODE, LOCK_DAYS));
    return new LocalAnchorStore(Path.of(required(env, DIR)));
  }

  /** {@code endpoint} is null except in tests. */
  static S3AnchorStore s3(
      Map<String, String> env, boolean verifier, AwsCredentialsProvider credentials, URI endpoint) {
    refuse(env, List.of(DIR));
    refuseOtherSources(env, System.getProperties().stringPropertyNames());
    String region = matching(env, REGION, "[a-z]{2}(-[a-z]+)+-\\d");
    var location =
        new S3AnchorStore.Location(
            // A plain bucket: no access point alias, no directory or table bucket.
            matching(env, BUCKET, "(?!.*(--|-s3alias$))[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"),
            matching(env, OWNER, "\\d{12}"));
    Optional<S3AnchorStore.ExpectedLock> lock = Optional.empty();
    if (verifier) {
      lock =
          Optional.of(
              new S3AnchorStore.ExpectedLock(
                  matching(env, LOCK_MODE, "COMPLIANCE|GOVERNANCE"),
                  Duration.ofDays(Long.parseLong(matching(env, LOCK_DAYS, "[1-9]\\d{0,4}")))));
    }
    return new S3AnchorStore(
        S3AnchorStore.client(
            Region.of(region), credentials, endpoint, S3AnchorStore.Limits.DEFAULT),
        location,
        lock);
  }

  /**
   * Settings by which the AWS library would send anchors, reads or the workload's token to another
   * address or a proxy, or take credentials from elsewhere. Of the credential addresses only those
   * of the EKS Pod Identity agent are accepted; ECS gives a path on its own fixed address.
   */
  static void refuseOtherSources(Map<String, String> env, Iterable<String> properties) {
    for (Map.Entry<String, String> e : env.entrySet()) {
      boolean elsewhere =
          e.getKey().startsWith("AWS_ENDPOINT_URL")
              || e.getKey().equals("AWS_CONTAINER_SERVICE_ENDPOINT")
              || PROXY.matcher(e.getKey()).matches()
              || e.getKey().equals("AWS_CONTAINER_CREDENTIALS_FULL_URI")
                  && !POD_IDENTITY.contains(e.getValue())
              // Appended to the ECS address as it is: "@host" or ".host" would change the host.
              || e.getKey().equals("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI")
                  && !e.getValue().matches("/[A-Za-z0-9/_-]+");
      if (elsewhere) {
        throw new IllegalArgumentException(e.getKey() + " must not be set to this");
      }
    }
    for (String name : properties) {
      if (name.startsWith("aws.") || name.matches("(https?|socks)\\.?[pP]roxyHost")) {
        throw new IllegalArgumentException(name + " must not be set");
      }
    }
  }

  /** The workload's role (EKS Pod Identity or an ECS task role); never keys from settings. */
  static AwsCredentialsProvider credentials() {
    return ContainerCredentialsProvider.create();
  }

  private static void refuse(Map<String, String> env, List<String> names) {
    for (String name : names) {
      if (!env.getOrDefault(name, "").isBlank()) {
        throw new IllegalArgumentException(name + " does not fit " + STORE);
      }
    }
  }

  private static String matching(Map<String, String> env, String name, String pattern) {
    String value = required(env, name);
    if (!value.matches(pattern)) {
      throw new IllegalArgumentException(name + " is not valid");
    }
    return value;
  }

  /** The address of a local or test database, with TLS parameters at most. */
  static String databaseUrl(Map<String, String> env) {
    String url = required(env, "PSC_DB_URL");
    if (!DATABASE.matcher(url).matches()) {
      throw new IllegalArgumentException("PSC_DB_URL is not valid");
    }
    return url;
  }

  /** What a report says about the store it used. */
  static Map<String, String> description(Map<String, String> env) {
    Map<String, String> d = new LinkedHashMap<>();
    d.put("store", env.get(STORE));
    if (isS3(env)) {
      d.put("bucket", env.get(BUCKET));
      d.put("lockMode", env.get(LOCK_MODE));
      d.put("lockDays", env.get(LOCK_DAYS));
    }
    return d;
  }

  static String required(Map<String, String> env, String name) {
    String value = env.getOrDefault(name, "");
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
