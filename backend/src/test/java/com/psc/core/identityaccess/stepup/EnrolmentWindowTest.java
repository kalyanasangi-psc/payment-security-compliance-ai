package com.psc.core.identityaccess.stepup;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.TestPropertySource;

/** The first key must be registered soon after sign-in (ADR-0032 §6; window shortened here). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
@TestPropertySource(properties = "psc.webauthn.first-enrolment-window=2s")
class EnrolmentWindowTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Test
  void firstKeyIsRefusedAfterTheWindow() throws InterruptedException {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("win"), "evidence_contributor");
    Thread.sleep(2_500);
    HttpResponse<String> response = new Passkey().register(user.browser());
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(Json.read(response.body()).path("code").asString())
        .isEqualTo("ENROLMENT_NOT_ALLOWED");
  }
}
