package com.psc.core.connections.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.web.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Which addresses can be connected, and where practice servers are refused. */
class CatalogueTest {

  private static final String PRACTICE = "http://127.0.0.1:8092";

  private static Catalogue in(String profile, String practice) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profile);
    return new Catalogue(environment, "", practice);
  }

  @Test
  void practiceServersExistOnlyForDevelopmentAndOnThisMachine() {
    assertThat(in("local", PRACTICE).address("jenkins", PRACTICE).practice()).isTrue();
    assertThat(in("prod", "").address("github", null).practice()).isFalse();
    for (String profile : List.of("prod", "staging", "default")) {
      assertThatThrownBy(() -> in(profile, PRACTICE)).isInstanceOf(IllegalStateException.class);
    }
    for (String address :
        List.of("http://10.0.0.1:80", "http://localhost:8092", PRACTICE + "/x", "https://a.b")) {
      assertThatThrownBy(() -> in("local", address)).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void aJenkinsAddressIsHttpsWithoutLogin() {
    Catalogue catalogue = in("prod", "");
    assertThat(catalogue.address("jenkins", "https://ci.example.test/jenkins/").baseUrl())
        .isEqualTo("https://ci.example.test/jenkins");
    for (String address :
        List.of(
            PRACTICE,
            "http://ci.example.test",
            "https://user:pw@ci.example.test",
            "https://ci.example.test?a=b",
            "https://ci.example.test#a",
            "https://ci.example.test/a/../b",
            "https:///jenkins",
            "https://a b")) {
      assertThatThrownBy(() -> catalogue.address("jenkins", address))
          .as(address)
          .isInstanceOf(ApiException.class);
    }
    assertThatThrownBy(() -> catalogue.address("jenkins", null)).isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> catalogue.address("other", "https://ci.example.test"))
        .isInstanceOf(ApiException.class);
  }
}
