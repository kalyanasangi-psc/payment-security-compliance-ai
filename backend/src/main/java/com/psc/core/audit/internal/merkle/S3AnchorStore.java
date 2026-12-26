package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.EncodingType;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;

/**
 * Anchors in a locked S3 bucket (ADR-0017 amendments 4 and 5; {@code
 * infrastructure/policies/log-archive}). Every write is one {@code PutObject} with {@code
 * If-None-Match: *} and a SHA-256 checksum; the bucket sets the lock, so none is sent. Every call
 * names the account that must own the bucket.
 *
 * <p>Only S3's own answer {@code NoSuchKey} means "absent". A refusal, a timeout, a missing bucket
 * or a listing that breaks off is an {@link IOException}, never "nothing there".
 *
 * <p>With an {@link ExpectedLock} (the verifier) it lists object versions instead of objects, and
 * {@link #weaknesses} reports hidden or repeated anchors and locks weaker than expected. An
 * instance is not safe for use by several threads.
 */
final class S3AnchorStore implements AnchorStore {

  /** The lock every anchor must carry, from the verifier's settings and not from the bucket. */
  record ExpectedLock(String mode, Duration period) {}

  /** Time limits of one HTTP attempt and of a whole call with its retries. */
  record Limits(Duration connect, Duration attempt, Duration call) {
    static final Limits DEFAULT =
        new Limits(Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(90));
  }

  /** The bucket and the 12-digit account that owns it. */
  record Location(String bucket, String owner) {}

  private record Fetched(GetObjectResponse response, byte[] content) {}

  /** Larger than any anchor or restore record; what could not be read back is not written. */
  static final int MAX_BYTES = 32 * 1024 * 1024;

  private static final int CONFLICT_ATTEMPTS = 3;
  private static final Duration CONFLICT_PAUSE = Duration.ofMillis(200);
  // S3 counts the lock from its own creation time; the tolerance only covers rounding.
  private static final Duration LOCK_TOLERANCE = Duration.ofMinutes(1);
  private static final Pattern KEY =
      Pattern.compile(LocalAnchorStore.CHAIN_KEY_RE + "|" + LocalAnchorStore.RESTORE_KEY_RE);

  private final S3Client client;
  private final String bucket;
  private final String owner;
  private final Optional<ExpectedLock> expected;

  private final Set<String> listed = new TreeSet<>();
  private final Set<String> versioned = new TreeSet<>();
  private final Set<String> weakLock = new TreeSet<>();
  private final Set<String> lockSeen = new HashSet<>();

  S3AnchorStore(S3Client client, Location location, Optional<ExpectedLock> expected) {
    this.client = client;
    this.bucket = location.bucket();
    this.owner = location.owner();
    this.expected = expected;
  }

  /**
   * The S3 client. Nothing comes from AWS configuration files; {@code endpoint} is null except in
   * tests ({@link AnchorStores} refuses the environment settings that would change it).
   */
  static S3Client client(
      Region region, AwsCredentialsProvider credentials, URI endpoint, Limits limits) {
    var builder =
        S3Client.builder()
            .region(region)
            .credentialsProvider(credentials)
            .httpClientBuilder(
                UrlConnectionHttpClient.builder()
                    .connectionTimeout(limits.connect())
                    .socketTimeout(limits.attempt()))
            .serviceConfiguration(c -> c.chunkedEncodingEnabled(false))
            .overrideConfiguration(c ->
                c.apiCallAttemptTimeout(limits.attempt())
                    .apiCallTimeout(limits.call())
                    .retryStrategy(RetryMode.STANDARD)
                    .defaultProfileFile(ProfileFile.aggregator().build()));
    if (endpoint != null) {
      builder.endpointOverride(endpoint).forcePathStyle(true);
    }
    return builder.build();
  }

  @Override
  public Put putIfAbsent(String key, byte[] content) throws IOException {
    requireKey(key);
    if (content.length > MAX_BYTES) {
      throw new IOException("the anchor is too large");
    }
    String checksum = Base64.getEncoder().encodeToString(sha256(content));
    for (int attempt = 1; ; attempt++) {
      try {
        client.putObject(
            r ->
                r.bucket(bucket)
                    .expectedBucketOwner(owner)
                    .key(key)
                    .contentType("application/json")
                    .checksumAlgorithm(ChecksumAlgorithm.SHA256)
                    .checksumSHA256(checksum)
                    .ifNoneMatch("*"),
            RequestBody.fromBytes(content));
        return Put.CREATED;
      } catch (AwsServiceException e) {
        if (e.statusCode() == 412) {
          // Also the answer to a retry of a write that had succeeded: compared, not assumed.
          byte[] stored;
          try {
            stored =
                get(key)
                    .orElseThrow(() -> new IOException("the anchor exists but cannot be read", e));
          } catch (InvalidObject invalid) {
            return Put.EXISTS_DIFFERENT;
          }
          return Arrays.equals(stored, content) ? Put.EXISTS_SAME : Put.EXISTS_DIFFERENT;
        }
        // 409: another write or a delete of the same name is under way.
        if (e.statusCode() != 409 || attempt == CONFLICT_ATTEMPTS) {
          throw failure("PutObject", e);
        }
        pause(CONFLICT_PAUSE.multipliedBy(attempt));
      } catch (SdkException | IllegalStateException | UncheckedIOException e) {
        throw failure("PutObject", e);
      }
    }
  }

  @Override
  public Optional<byte[]> get(String key) throws IOException {
    requireKey(key);
    Fetched fetched;
    try {
      fetched = fetch(key, MAX_BYTES);
    } catch (AwsServiceException e) {
      if (absent(e)) {
        return Optional.empty();
      }
      throw failure("GetObject", e);
    } catch (SdkException | IllegalStateException | UncheckedIOException e) {
      throw failure("GetObject", e);
    }
    if (fetched.content() == null) {
      throw new InvalidObject();
    }
    GetObjectResponse r = fetched.response();
    checkLock(key, r.objectLockModeAsString(), r.objectLockRetainUntilDate(), r.lastModified());
    return Optional.of(fetched.content());
  }

  /**
   * Reads instead of asking with {@code HeadObject}: a HEAD answer has no body, so a missing object
   * and a missing bucket look the same. An object hidden by a delete marker counts as existing.
   */
  @Override
  public boolean exists(String key) throws IOException {
    requireKey(key);
    try {
      fetch(key, 0);
      return true;
    } catch (AwsServiceException e) {
      if (absent(e)) {
        return e.awsErrorDetails()
            .sdkHttpResponse()
            .firstMatchingHeader("x-amz-delete-marker")
            .filter("true"::equalsIgnoreCase)
            .isPresent();
      }
      throw failure("GetObject", e);
    } catch (SdkException | IllegalStateException | UncheckedIOException e) {
      throw failure("GetObject", e);
    }
  }

  @Override
  public List<String> keys() throws IOException {
    return expected.isPresent() ? versions() : objects();
  }

  @Override
  public List<Weakness> weaknesses() throws IOException {
    if (expected.isEmpty()) {
      return List.of();
    }
    // Objects nobody needed to read, such as the steps of a restore, are asked for their lock.
    for (String key : listed) {
      if (!lockSeen.contains(key)) {
        HeadObjectResponse r =
            call(
                "HeadObject",
                () -> client.headObject(q -> q.bucket(bucket).expectedBucketOwner(owner).key(key)));
        checkLock(key, r.objectLockModeAsString(), r.objectLockRetainUntilDate(), r.lastModified());
      }
    }
    List<Weakness> all = new ArrayList<>();
    versioned.forEach(k -> all.add(new Weakness(k, "ANCHOR_VERSIONED")));
    weakLock.forEach(k -> all.add(new Weakness(k, "ANCHOR_LOCK_WEAK")));
    return all;
  }

  // Names are asked for encoded: S3 allows characters that XML cannot carry, and one such name
  // would make every list unreadable.
  private List<String> objects() throws IOException {
    List<String> keys = new ArrayList<>();
    String token = null;
    while (true) {
      String from = token;
      ListObjectsV2Response page =
          call(
              "ListObjectsV2",
              () ->
                  client.listObjectsV2(r ->
                      r.bucket(bucket)
                          .expectedBucketOwner(owner)
                          .encodingType(EncodingType.URL)
                          .continuationToken(from)));
      page.contents().forEach(o -> keys.add(o.key()));
      if (!Boolean.TRUE.equals(page.isTruncated())) {
        requireComplete(page.isTruncated());
        return keys;
      }
      token = page.nextContinuationToken();
      requireProgress(token, from);
    }
  }

  /** Keys whose newest version is an object; everything else about versions is a weakness. */
  private List<String> versions() throws IOException {
    listed.clear();
    versioned.clear();
    weakLock.clear();
    lockSeen.clear();
    Set<String> seen = new HashSet<>();
    String keyMarker = null;
    String versionMarker = null;
    while (true) {
      String fromKey = keyMarker;
      String fromVersion = versionMarker;
      ListObjectVersionsResponse page =
          call(
              "ListObjectVersions",
              () ->
                  client.listObjectVersions(r ->
                      r.bucket(bucket)
                          .expectedBucketOwner(owner)
                          .encodingType(EncodingType.URL)
                          .keyMarker(fromKey)
                          .versionIdMarker(fromVersion)));
      for (var version : page.versions()) {
        if (!seen.add(version.key())) {
          versioned.add(version.key());
        }
        if (Boolean.TRUE.equals(version.isLatest())) {
          listed.add(version.key());
        }
      }
      for (var marker : page.deleteMarkers()) {
        seen.add(marker.key());
        versioned.add(marker.key());
      }
      if (!Boolean.TRUE.equals(page.isTruncated())) {
        requireComplete(page.isTruncated());
        // An object without a newest version makes no sense: reported, not dropped.
        seen.stream().filter(k -> !listed.contains(k)).forEach(versioned::add);
        return List.copyOf(listed);
      }
      keyMarker = page.nextKeyMarker();
      versionMarker = page.nextVersionIdMarker();
      requireProgress(
          keyMarker == null ? null : keyMarker + "\n" + versionMarker,
          fromKey + "\n" + fromVersion);
    }
  }

  /** An answer that does not say whether it is complete is not taken for a complete list. */
  private static void requireComplete(Boolean truncated) throws IOException {
    if (truncated == null) {
      throw new IOException("the anchor store's listing does not say whether it is complete");
    }
  }

  private static void requireProgress(String next, String current) throws IOException {
    if (next == null || next.isEmpty() || next.equals(current)) {
      throw new IOException("the anchor store's listing broke off");
    }
  }

  private void checkLock(String key, String mode, Instant until, Instant created) {
    if (expected.isEmpty()) {
      return;
    }
    lockSeen.add(key);
    ExpectedLock lock = expected.get();
    if (!lock.mode().equals(mode)
        || until == null
        || created == null
        || until.isBefore(created.plus(lock.period()).minus(LOCK_TOLERANCE))) {
      weakLock.add(key);
    }
  }

  /** The object, with its content only if that has at most {@code limit} bytes. */
  private Fetched fetch(String key, int limit) {
    return client.getObject(
        GetObjectRequest.builder().bucket(bucket).expectedBucketOwner(owner).key(key).build(),
        (response, in) -> {
          Long length = response.contentLength();
          if (length != null && length > limit) {
            in.abort();
            return new Fetched(response, null);
          }
          byte[] content = in.readNBytes(limit + 1);
          if (content.length > limit) {
            in.abort();
            return new Fetched(response, null);
          }
          return new Fetched(response, content);
        });
  }

  private static boolean absent(AwsServiceException e) {
    return e.statusCode() == 404
        && e.awsErrorDetails() != null
        && "NoSuchKey".equals(e.awsErrorDetails().errorCode())
        && e.awsErrorDetails().sdkHttpResponse() != null;
  }

  private static <T> T call(String operation, Supplier<T> request) throws IOException {
    try {
      return request.get();
    } catch (SdkException | IllegalStateException | UncheckedIOException e) {
      throw failure(operation, e);
    }
  }

  private static IOException failure(String operation, RuntimeException e) {
    String reason = e.getClass().getSimpleName();
    if (e instanceof AwsServiceException a && a.awsErrorDetails() != null) {
      reason = a.statusCode() + " " + a.awsErrorDetails().errorCode();
    } else if (e instanceof SdkServiceException s) {
      reason = String.valueOf(s.statusCode());
    }
    return new IOException("anchor store: " + operation + " failed: " + reason, e);
  }

  private static void pause(Duration duration) throws IOException {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while writing an anchor", e);
    }
  }

  private static void requireKey(String key) throws IOException {
    if (!KEY.matcher(key).matches()) {
      throw new IOException("invalid anchor key");
    }
  }

  private static byte[] sha256(byte[] content) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(content);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
