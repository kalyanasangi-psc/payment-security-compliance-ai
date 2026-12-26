package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What every anchor store must do; the batcher and the verifier rely on nothing else. */
abstract class AnchorStoreContract {

  static final String CHAIN = "tenant:0f0e0d0c-0b0a-4908-8706-050403020100";
  static final String RESTORE = "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/";

  AnchorStore store;

  abstract AnchorStore open() throws IOException;

  @BeforeEach
  void openStore() throws IOException {
    store = open();
  }

  static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void aKeyIsWrittenOnceAndNeverReplaced() throws IOException {
    String key = AnchorStore.key(CHAIN, 1);
    assertThat(store.exists(key)).isFalse();
    assertThat(store.get(key)).isEmpty();
    assertThat(store.putIfAbsent(key, bytes("a"))).isEqualTo(AnchorStore.Put.CREATED);
    assertThat(store.putIfAbsent(key, bytes("a"))).isEqualTo(AnchorStore.Put.EXISTS_SAME);
    assertThat(store.putIfAbsent(key, bytes("b"))).isEqualTo(AnchorStore.Put.EXISTS_DIFFERENT);
    assertThat(store.get(key)).contains(bytes("a"));
    assertThat(store.exists(key)).isTrue();
    assertThat(store.keys()).containsExactly(key);
    assertThat(store.weaknesses()).isEmpty();
  }

  @Test
  void everyKindOfKeyIsStoredAndListed() throws IOException {
    List<String> keys =
        List.of(
            AnchorStore.key("platform", 1),
            AnchorStore.key(CHAIN, 3, 1),
            RESTORE + "body.json",
            RESTORE + "verification.json",
            RESTORE + "steps/1.json",
            RESTORE + "approvals/sre-lead/" + "ab".repeat(32) + ".sig");
    assertThat(store.keys()).isEmpty();
    for (String key : keys) {
      assertThat(store.putIfAbsent(key, bytes(key))).isEqualTo(AnchorStore.Put.CREATED);
    }
    assertThat(store.keys()).containsExactlyInAnyOrderElementsOf(keys);
    assertThat(store.weaknesses()).isEmpty();
  }

  @Test
  void otherKeysAreRefused() {
    for (String key :
        List.of(
            "",
            "chains/platform/1.json",
            "chains/platform/../../x/000000000001.json",
            "chains/" + CHAIN + "/e0000/000000000001.json",
            "/" + AnchorStore.key(CHAIN, 1),
            AnchorStore.key(CHAIN, 1) + "\n",
            RESTORE + "other.json")) {
      assertThatThrownBy(() -> store.putIfAbsent(key, bytes("x")))
          .as(key)
          .isInstanceOf(IOException.class);
      assertThatThrownBy(() -> store.get(key)).as(key).isInstanceOf(IOException.class);
      assertThatThrownBy(() -> store.exists(key)).as(key).isInstanceOf(IOException.class);
    }
  }

  @Test
  void aLongListIsComplete() throws IOException {
    List<String> keys = new ArrayList<>();
    for (int i = 1; i <= manyKeys(); i++) {
      keys.add(AnchorStore.key(CHAIN, i));
      store.putIfAbsent(keys.get(i - 1), bytes("x"));
    }
    assertThat(store.keys()).containsExactlyInAnyOrderElementsOf(keys);
  }

  int manyKeys() {
    return 30;
  }
}
