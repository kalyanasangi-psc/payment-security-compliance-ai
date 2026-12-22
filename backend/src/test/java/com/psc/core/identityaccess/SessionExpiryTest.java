package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

/** Absolute session lifetime is enforced even while the session is in use. */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
@TestPropertySource(properties = "psc.session.absolute-lifetime=3s")
class SessionExpiryTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Test
  void sessionEndsAtAbsoluteLifetime() throws InterruptedException {
    var browser = Users.signIn(port, Fixtures.tenant("exp"), "org_admin").browser();
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(200);
    Thread.sleep(3_500);
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }
}
