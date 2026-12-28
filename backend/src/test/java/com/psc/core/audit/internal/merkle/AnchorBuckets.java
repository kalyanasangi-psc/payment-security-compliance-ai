package com.psc.core.audit.internal.merkle;

import com.psc.core.support.Moto;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketLocationConstraint;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;

/** Buckets in the emulator, set up as {@code modules/audit-anchors} does: versions and a lock. */
public final class AnchorBuckets {

  static final String OWNER = "123456789012";
  static final Region REGION = Region.EU_CENTRAL_1;
  static final int DAYS = 30;

  /** Not a secret: the emulator accepts any value. */
  static final AwsCredentialsProvider ANYONE =
      StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));

  private AnchorBuckets() {}

  static S3Client client() {
    return S3AnchorStore.client(REGION, ANYONE, Moto.endpoint(), S3AnchorStore.Limits.DEFAULT);
  }

  /** A new bucket; {@code days} is its default lock, 0 for none. */
  static String create(S3Client s3, int days) {
    String bucket = "psc-cell-1-dev-audit-anchors-" + UUID.randomUUID().toString().substring(0, 18);
    s3.createBucket(b ->
        b.bucket(bucket)
            .objectLockEnabledForBucket(true)
            .createBucketConfiguration(
                c -> c.locationConstraint(BucketLocationConstraint.EU_CENTRAL_1)));
    if (days > 0) {
      s3.putObjectLockConfiguration(b ->
          b.bucket(bucket)
              .objectLockConfiguration(c ->
                  c.objectLockEnabled(ObjectLockEnabled.ENABLED)
                      .rule(r ->
                          r.defaultRetention(
                              d -> d.mode(ObjectLockRetentionMode.GOVERNANCE).days(days)))));
    }
    return bucket;
  }

  static S3AnchorStore batcher(S3Client s3, String bucket) {
    return new S3AnchorStore(s3, new S3AnchorStore.Location(bucket, OWNER), Optional.empty());
  }

  static S3AnchorStore verifier(S3Client s3, String bucket, String mode, int days) {
    return new S3AnchorStore(
        s3,
        new S3AnchorStore.Location(bucket, OWNER),
        Optional.of(new S3AnchorStore.ExpectedLock(mode, Duration.ofDays(days))));
  }

  static Map<String, String> settings(String bucket) {
    Map<String, String> env = new HashMap<>();
    env.put("PSC_AUDIT_ANCHOR_STORE", "s3");
    env.put("PSC_AUDIT_ANCHOR_BUCKET", bucket);
    env.put("PSC_AUDIT_ANCHOR_REGION", REGION.id());
    env.put("PSC_AUDIT_ANCHOR_OWNER", OWNER);
    env.put("PSC_AUDIT_ANCHOR_LOCK_MODE", "GOVERNANCE");
    env.put("PSC_AUDIT_ANCHOR_LOCK_DAYS", Integer.toString(DAYS));
    return env;
  }

  static AnchorStores.Opener opener(boolean verifier, URI endpoint) {
    return env -> AnchorStores.s3(env, verifier, ANYONE, endpoint);
  }
}
