package com.psc.core.packregistry.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The interim pack command runs only under the local or test profile (ADR-0034 §8). */
class PackOperatorMainTest {

  @Test
  void onlyLocalAndTestProfilesMayRunTheCommand() {
    assertThat(PackOperatorMain.devProfile("local")).isTrue();
    assertThat(PackOperatorMain.devProfile("aws, test")).isTrue();
    assertThat(PackOperatorMain.devProfile("")).isFalse();
    assertThat(PackOperatorMain.devProfile("prod")).isFalse();
    assertThat(PackOperatorMain.devProfile("aws,localhost,testing")).isFalse();
  }
}
