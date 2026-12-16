package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Write-once local anchors: create-only, never replaced, no links, strict keys. */
class LocalAnchorStoreTest {

  private static final String CHAIN = "tenant:0f0e0d0c-0b0a-4908-8706-050403020100";

  @TempDir Path dir;
  @TempDir Path elsewhere;

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void anchorsAreCreatedOnceAndNeverReplaced() throws IOException {
    LocalAnchorStore store = new LocalAnchorStore(dir);
    String key = AnchorStore.key(CHAIN, 1);
    assertThat(store.putIfAbsent(key, bytes("a"))).isEqualTo(AnchorStore.Put.CREATED);
    assertThat(store.putIfAbsent(key, bytes("a"))).isEqualTo(AnchorStore.Put.EXISTS_SAME);
    assertThat(store.putIfAbsent(key, bytes("b"))).isEqualTo(AnchorStore.Put.EXISTS_DIFFERENT);
    assertThat(store.get(key)).contains(bytes("a"));
    assertThat(store.keys()).containsExactly(key);
    assertThat(Files.isWritable(dir.resolve(key))).isFalse();
    try (var staged = Files.list(dir.resolve(".staging"))) {
      assertThat(staged).as("no temporary files left").isEmpty();
    }
  }

  @Test
  void keysAreStrictAndLinksAreRefused() throws IOException {
    LocalAnchorStore store = new LocalAnchorStore(dir);
    for (String bad :
        new String[] {
          "chains/tenant:------------------------------------/000000000001.json",
          "chains/platform/../../x/000000000001.json",
          "chains/platform/1.json"
        }) {
      assertThatThrownBy(() -> store.putIfAbsent(bad, bytes("x"))).isInstanceOf(IOException.class);
    }
    Files.createDirectories(dir.resolve("chains"));
    Files.createSymbolicLink(dir.resolve("chains").resolve(CHAIN), elsewhere);
    assertThatThrownBy(() -> store.putIfAbsent(AnchorStore.key(CHAIN, 1), bytes("x")))
        .isInstanceOf(IOException.class);
    assertThat(store.keys()).anyMatch(k -> k.endsWith("#link"));
  }

  @Test
  void aLinkAtTheKeyIsNeverTrusted() throws IOException {
    LocalAnchorStore store = new LocalAnchorStore(dir);
    String key = AnchorStore.key(CHAIN, 1);
    Path target = elsewhere.resolve("same.json");
    Files.write(target, bytes("same"));
    Files.createDirectories(dir.resolve(key).getParent());
    Files.createSymbolicLink(dir.resolve(key), target);
    assertThat(store.putIfAbsent(key, bytes("same"))).isEqualTo(AnchorStore.Put.EXISTS_DIFFERENT);
    assertThat(store.get(key)).isEmpty();
  }

  @Test
  void epochKeysAndRestoreRecordsAreAcceptedAndListed() throws IOException {
    LocalAnchorStore store = new LocalAnchorStore(dir);
    String epochKey = AnchorStore.key(CHAIN, 3, 1);
    assertThat(epochKey).isEqualTo("chains/" + CHAIN + "/e0003/000000000001.json");
    String body = "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/body.json";
    String sig =
        "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/approvals/sre-lead/"
            + "ab".repeat(32)
            + ".sig";
    String step = "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/steps/1.json";
    for (String key : java.util.List.of(epochKey, body, sig, step)) {
      assertThat(store.putIfAbsent(key, bytes(key))).isEqualTo(AnchorStore.Put.CREATED);
      assertThat(store.exists(key)).isTrue();
    }
    assertThat(store.keys()).containsExactlyInAnyOrder(epochKey, body, sig, step);
    assertThat(store.exists(AnchorStore.key(CHAIN, 3, 2))).isFalse();
  }

  @Test
  void epochZeroHasOnlyTheAmendmentOneFormAndOtherKeysAreRefused() throws IOException {
    assertThat(AnchorStore.key(CHAIN, 0, 1)).isEqualTo(AnchorStore.key(CHAIN, 1));
    assertThat(AnchorStore.key(CHAIN, 1)).isEqualTo("chains/" + CHAIN + "/000000000001.json");
    assertThatThrownBy(() -> AnchorStore.key(CHAIN, 10_000, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AnchorStore.key(CHAIN, -1, 1))
        .isInstanceOf(IllegalArgumentException.class);
    LocalAnchorStore store = new LocalAnchorStore(dir);
    for (String key :
        java.util.List.of(
            "chains/" + CHAIN + "/e0000/000000000001.json",
            "chains/" + CHAIN + "/e1/000000000001.json",
            "restores/not-a-uuid/body.json",
            "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/other.json",
            "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/approvals/../body.json")) {
      assertThatThrownBy(() -> store.putIfAbsent(key, bytes("x")))
          .as(key)
          .isInstanceOf(IOException.class);
    }
  }

  @Test
  void anythingAtANextKeyCountsAsExisting() throws IOException {
    LocalAnchorStore store = new LocalAnchorStore(dir);
    String key = AnchorStore.key(CHAIN, 7);
    Path file = dir.resolve(key);
    Files.createDirectories(file.getParent());
    Files.createSymbolicLink(file, elsewhere.resolve("target"));
    assertThat(store.exists(key)).as("a dangling link fails closed").isTrue();
    assertThat(store.get(key)).isEmpty();
  }
}
