package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;

/** The S3 store against the emulator, as the batcher uses it; and what only the verifier sees. */
class S3AnchorStoreTest extends AnchorStoreContract {

  private static S3Client s3;
  private String bucket;

  @BeforeAll
  static void client() {
    s3 = AnchorBuckets.client();
  }

  @AfterAll
  static void close() {
    s3.close();
  }

  @Override
  AnchorStore open() {
    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS);
    return AnchorBuckets.batcher(s3, bucket);
  }

  /** More than S3 puts on one page. */
  @Override
  int manyKeys() {
    return 1005;
  }

  private S3AnchorStore verifier() {
    return AnchorBuckets.verifier(s3, bucket, "GOVERNANCE", AnchorBuckets.DAYS);
  }

  private static List<AnchorStore.Weakness> weaknesses(S3AnchorStore store) throws IOException {
    store.keys();
    return store.weaknesses();
  }

  private void overwrite(String key, String content) {
    s3.putObject(b -> b.bucket(bucket).key(key), RequestBody.fromString(content));
  }

  @Test
  void aBucketSetUpAsPlannedHasNoWeaknessReadOrNot() throws IOException {
    String read = AnchorStore.key(CHAIN, 1);
    String unread = RESTORE + "steps/1.json";
    store.putIfAbsent(read, bytes("a"));
    store.putIfAbsent(unread, bytes("b"));
    S3AnchorStore verifier = verifier();
    assertThat(verifier.keys()).containsExactly(read, unread);
    assertThat(verifier.get(read)).contains(bytes("a"));
    assertThat(verifier.weaknesses()).isEmpty();
  }

  @Test
  void aHiddenAnchorIsReported() throws IOException {
    String key = AnchorStore.key(CHAIN, 1);
    store.putIfAbsent(key, bytes("a"));
    s3.deleteObject(b -> b.bucket(bucket).key(key));
    S3AnchorStore verifier = verifier();
    assertThat(verifier.keys()).isEmpty();
    assertThat(verifier.weaknesses())
        .containsExactly(new AnchorStore.Weakness(key, "ANCHOR_VERSIONED"));
    assertThat(verifier.get(key)).isEmpty();
  }

  @Test
  void anAnchorWrittenTwiceIsReported() throws IOException {
    String key = AnchorStore.key(CHAIN, 1);
    store.putIfAbsent(key, bytes("a"));
    overwrite(key, "a");
    S3AnchorStore verifier = verifier();
    assertThat(verifier.keys()).containsExactly(key);
    assertThat(verifier.weaknesses())
        .containsExactly(new AnchorStore.Weakness(key, "ANCHOR_VERSIONED"));
  }

  @Test
  void versionsAreFoundAcrossPages() throws IOException {
    for (int i = 1; i <= 505; i++) {
      overwrite(AnchorStore.key(CHAIN, i), "a");
      overwrite(AnchorStore.key(CHAIN, i), "b");
    }
    assertThat(verifier().keys()).hasSize(505);
    assertThat(weaknesses(verifier())).hasSize(505);
  }

  @Test
  void weakLocksAreReportedWhetherTheObjectWasReadOrNot() throws IOException {
    String key = AnchorStore.key(CHAIN, 1);
    AnchorStore.Weakness weak = new AnchorStore.Weakness(key, "ANCHOR_LOCK_WEAK");
    store.putIfAbsent(key, bytes("a"));
    int days = AnchorBuckets.DAYS;
    assertThat(weaknesses(AnchorBuckets.verifier(s3, bucket, "COMPLIANCE", days)))
        .as("another mode")
        .containsExactly(weak);
    assertThat(weaknesses(AnchorBuckets.verifier(s3, bucket, "GOVERNANCE", days + 1)))
        .as("a day too short")
        .containsExactly(weak);
    S3AnchorStore reader = AnchorBuckets.verifier(s3, bucket, "GOVERNANCE", days + 1);
    reader.keys();
    reader.get(key);
    assertThat(reader.weaknesses()).as("seen while reading").containsExactly(weak);

    String open = AnchorBuckets.create(s3, 0);
    AnchorBuckets.batcher(s3, open).putIfAbsent(key, bytes("a"));
    assertThat(weaknesses(AnchorBuckets.verifier(s3, open, "GOVERNANCE", 1)))
        .as("no lock")
        .containsExactly(weak);
  }

  @Test
  void aLongerLockThanExpectedIsFine() throws IOException {
    String key = AnchorStore.key(CHAIN, 1);
    s3.putObject(
        b ->
            b.bucket(bucket)
                .key(key)
                .objectLockMode(ObjectLockMode.GOVERNANCE)
                .objectLockRetainUntilDate(Instant.now().plus(90, ChronoUnit.DAYS)),
        RequestBody.fromString("a"));
    assertThat(weaknesses(verifier())).isEmpty();
  }

  @Test
  void aMissingBucketIsAnErrorAndNotAnEmptyStore() {
    S3AnchorStore lost = AnchorBuckets.batcher(s3, "psc-test-no-such-bucket");
    String key = AnchorStore.key(CHAIN, 1);
    assertThatThrownBy(() -> lost.exists(key)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> lost.get(key)).isInstanceOf(IOException.class);
    assertThatThrownBy(lost::keys).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> lost.putIfAbsent(key, bytes("a"))).isInstanceOf(IOException.class);
  }
}
