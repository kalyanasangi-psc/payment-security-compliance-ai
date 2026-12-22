package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

/** Above the global cap of pending sign-ins, new sign-ins are refused with 429. */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
@TestPropertySource(properties = "psc.login.max-pending=1")
class LoginThrottleTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private final String marker = "throttle-" + UUID.randomUUID();

  @AfterEach
  void cleanUp() {
    Fixtures.exec("DELETE FROM psc.oauth_login_request WHERE state_hash = ?", marker);
  }

  @Test
  void refusesNewSignInsAboveTheCap() {
    Fixtures.exec(
        "INSERT INTO psc.oauth_login_request (state_hash, binding_hash, payload, expires_at)"
            + " VALUES (?, 'x', '\\x00', now() + interval '5 minutes')",
        marker);
    HttpResponse<String> response = new Browser(port).get("/api/v1/auth/login");
    assertThat(response.statusCode()).isEqualTo(429);
    assertThat(Json.read(response.body()).path("code").asString()).isEqualTo("LOGIN_THROTTLED");
  }
}
