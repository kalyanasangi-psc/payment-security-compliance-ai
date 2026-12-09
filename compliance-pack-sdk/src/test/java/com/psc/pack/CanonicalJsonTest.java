package com.psc.pack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.json.CanonicalJson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Canonicalisation vectors (RFC 8785 subset used by ADR-0032 §4), written independently. */
class CanonicalJsonTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static String canon(String json) {
    return CanonicalJson.canonicalize(JSON.readTree(json));
  }

  @Test
  void sortsKeysByCodePointAndRemovesWhitespace() {
    assertThat(canon("{ \"b\" : 1, \"a\" : [ true, null, \"x\" ], \"A\": {\"z\":0,\"y\":-5} }"))
        .isEqualTo("{\"A\":{\"y\":-5,\"z\":0},\"a\":[true,null,\"x\"],\"b\":1}");
  }

  @Test
  void sortsSupplementaryCharactersByCodePointNotUtf16() {
    // U+FB01 (UTF-16 0xFB01) sorts before U+1F600 (UTF-16 0xD83D…) by code point.
    assertThat(canon("{\"\\ud83d\\ude00\":1,\"\\ufb01\":2}"))
        .isEqualTo("{\"\ufb01\":2,\"\ud83d\ude00\":1}");
  }

  @Test
  void escapesOnlyWhatRfc8785Escapes() {
    assertThat(canon("{\"k\":\"q\\\" b\\\\ n\\n t\\t c\\u0001 e\\u20ac s/\"}"))
        .isEqualTo("{\"k\":\"q\\\" b\\\\ n\\n t\\t c\\u0001 e\u20ac s/\"}");
  }

  @Test
  void keepsIntegersExactly() {
    assertThat(canon("{\"n\":12345678901234567890}")).isEqualTo("{\"n\":12345678901234567890}");
  }

  @Test
  void rejectsFloatsAndUnpairedSurrogates() {
    assertThatThrownBy(() -> canon("{\"f\":1.5}")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> canon("{\"s\":\"a\\ud800\"}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> canon("{\"s\":\"\\udc00b\"}"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
