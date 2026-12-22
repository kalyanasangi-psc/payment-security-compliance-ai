package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

/** Idle sessions expire (Spring Session JDBC max inactive interval). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
@TestPropertySource(properties = {"server.servlet.session.timeout=2s", "spring.session.timeout=2s"})
class SessionIdleTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Test
  void idleSessionExpires() throws InterruptedException {
    var browser = Users.signIn(port, Fixtures.tenant("idle"), "org_admin").browser();
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(200);
    Thread.sleep(3_000);
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }
}
