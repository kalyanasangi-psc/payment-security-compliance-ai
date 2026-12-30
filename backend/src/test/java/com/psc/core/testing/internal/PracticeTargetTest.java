package com.psc.core.testing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Outside this machine nothing can be tested. */
class PracticeTargetTest {

  private static MockEnvironment profile(String name) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(name);
    return environment;
  }

  @Test
  void withoutThePracticeWebsiteThereIsNoTarget() {
    PracticeTarget none = new PracticeTarget(profile("prod"), 0);
    assertThat(none.addresses()).isEmpty();
    assertThat(none.holds(PracticeTarget.ADDRESS, UUID.randomUUID(), "x")).isFalse();
  }

  @Test
  void aPracticeWebsiteOutsideTheLocalAndTestProfilesStopsTheStart() {
    assertThatThrownBy(() -> new PracticeTarget(profile("prod"), 8092))
        .isInstanceOf(IllegalStateException.class);
    assertThat(new PracticeTarget(profile("local"), 8092).addresses())
        .containsExactly(PracticeTarget.ADDRESS);
  }
}
