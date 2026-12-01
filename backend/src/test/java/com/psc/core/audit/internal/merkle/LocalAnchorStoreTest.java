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
}
