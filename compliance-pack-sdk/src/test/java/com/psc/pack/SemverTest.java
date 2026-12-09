package com.psc.pack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.semver.Semver;
import org.junit.jupiter.api.Test;

class SemverTest {

  @Test
  void rangesUseSpaceSeparatedComparators() {
    assertThat(Semver.satisfies("1.0.0", ">=1.0.0 <2.0.0")).isTrue();
    assertThat(Semver.satisfies("2.0.0", ">=1.0.0 <2.0.0")).isFalse();
    assertThat(Semver.satisfies("1.2.3", "1.2.3")).isTrue();
    assertThat(Semver.satisfies("1.10.0", ">1.9.9")).isTrue();
    assertThat(Semver.satisfies("1.0.0-rc.1", ">=0.1.0")).isFalse();
    assertThatThrownBy(() -> Semver.satisfies("1.0.0", "^1.0.0 || 2.x"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
