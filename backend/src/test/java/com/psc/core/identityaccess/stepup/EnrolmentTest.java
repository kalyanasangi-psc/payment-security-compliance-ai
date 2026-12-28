package com.psc.core.identityaccess.stepup;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Credential enrolment and removal (ADR-0028 §6, ADR-0032 §6–7). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class EnrolmentTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Test
  void firstKeyIsRegisteredAndListedWithoutKeyMaterial() {
    Tenant tenant = Fixtures.tenant("en1");
    Users.SignedIn user = Users.signIn(port, tenant, "evidence_contributor");
    HttpResponse<String> registered = new Passkey().register(user.browser());
    assertThat(registered.statusCode()).as(registered.body()).isEqualTo(201);
    JsonNode list = Json.read(user.browser().get("/api/v1/me/webauthn/credentials").body());
    assertThat(list).hasSize(1);
    assertThat(list.get(0).path("status").asString()).isEqualTo("active");
    assertThat(list.get(0).has("publicKey")).isFalse();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE tenant_id = ?"
                    + " AND event_type = 'webauthn_credential.registered'",
                tenant.id()))
        .isEqualTo(1);
  }

  @Test
  void secondKeyNeedsStepUpWithTheFirst() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en2"), "evidence_contributor");
    Passkey first = new Passkey().enrol(user.browser());
    HttpResponse<String> withoutStepUp = new Passkey().register(user.browser());
    assertThat(withoutStepUp.statusCode()).isEqualTo(403);
    assertThat(Json.read(withoutStepUp.body()).path("code").asString())
        .isEqualTo("STEP_UP_REQUIRED");
    HttpResponse<String> withStepUp = new Passkey().register(user.browser(), first);
    assertThat(withStepUp.statusCode()).as(withStepUp.body()).isEqualTo(201);
  }

  @Test
  void authenticatorWithoutUserVerificationIsRefused() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en3"), "evidence_contributor");
    HttpResponse<String> response =
        new Passkey().withoutUserVerificationFlag().register(user.browser());
    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(Json.read(response.body()).path("code").asString())
        .isEqualTo("INVALID_REGISTRATION");
  }

  @Test
  void lastActiveKeyCannotBeRemovedButOthersCan() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en4"), "evidence_contributor");
    Passkey first = new Passkey().enrol(user.browser());
    String firstId =
        Json.read(user.browser().get("/api/v1/me/webauthn/credentials").body())
            .get(0)
            .path("credentialId")
            .asString();
    HttpResponse<String> last = remove(user.browser(), first, firstId);
    assertThat(last.statusCode()).isEqualTo(409);
    assertThat(new Passkey().register(user.browser(), first).statusCode()).isEqualTo(201);
    assertThat(remove(user.browser(), first, firstId).statusCode()).isEqualTo(204);
  }

  @Test
  void registrationOptionsAreSingleUseAndSessionBound() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en5"), "evidence_contributor");
    HttpResponse<String> options =
        user.browser().post("/api/v1/me/webauthn/registration-options", "{}", Map.of());
    String registrationId = Json.read(options.body()).path("registrationId").asString();
    Fixtures.exec(
        "UPDATE psc.step_up_challenge SET used_at = now() WHERE id = ?",
        UUID.fromString(registrationId));
    HttpResponse<String> reused =
        user.browser()
            .post(
                "/api/v1/me/webauthn/credentials",
                "{\"registrationId\":\"" + registrationId + "\",\"credential\":{}}",
                Map.of());
    assertThat(reused.statusCode()).isEqualTo(403);
  }

  @Test
  void credentialsOfOtherUsersAreInvisibleToTheAppRole() throws Exception {
    Tenant tenant = Fixtures.tenant("en6");
    Users.SignedIn a = Users.signIn(port, tenant, "org_admin");
    Users.SignedIn b = Users.signIn(port, tenant, "org_admin");
    new Passkey().enrol(a.browser());
    new Passkey().enrol(b.browser());
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement()
          .execute(
              "SELECT set_config('app.user_id', '"
                  + Fixtures.userId(tenant, a.subject())
                  + "', true)");
      try (ResultSet rs =
          c.createStatement().executeQuery("SELECT DISTINCT user_id FROM webauthn_credential")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getObject(1, UUID.class)).isEqualTo(Fixtures.userId(tenant, a.subject()));
        assertThat(rs.next()).isFalse();
      }
      c.rollback();
    }
  }

  @Test
  void sessionWithoutAnIdpAuthenticationTimeCannotRegisterAFirstKey() {
    Tenant tenant = Fixtures.tenant("en7");
    String subject = "nat-" + UUID.randomUUID();
    String email = subject + "@example.test";
    Fixtures.invite(tenant, email, "member", "evidence_contributor");
    Browser browser = new Browser(port);
    browser.login(subject, Fixtures.claimsWithoutAuthTime(tenant, email, true));
    HttpResponse<String> response = new Passkey().register(browser);
    assertThat(Json.read(response.body()).path("code").asString())
        .isEqualTo("ENROLMENT_NOT_ALLOWED");
  }

  @Test
  void reauthenticationAsksTheIdpForAFreshLogin() {
    Browser browser = new Browser(port);
    HttpResponse<String> start = browser.get("/api/v1/auth/login?reauth=true");
    assertThat(start.headers().firstValue("Location").orElseThrow())
        .contains("max_age=0")
        .contains("prompt=login");
    assertThat(browser.startLogin()).doesNotContain("max_age=0");
  }

  @Test
  void concurrentFirstRegistrationsAdmitOnlyOneKey() throws Exception {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en8"), "evidence_contributor");
    Passkey a = new Passkey();
    Passkey b = new Passkey();
    String bodyA = a.prepareRegistration(user.browser());
    String bodyB = b.prepareRegistration(user.browser());
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Future<HttpResponse<String>> first =
          pool.submit(
              () -> user.browser().post("/api/v1/me/webauthn/credentials", bodyA, Map.of()));
      java.util.concurrent.Future<HttpResponse<String>> second =
          pool.submit(
              () -> user.browser().post("/api/v1/me/webauthn/credentials", bodyB, Map.of()));
      int created = 0;
      for (HttpResponse<String> r : java.util.List.of(first.get(), second.get())) {
        if (r.statusCode() == 201) {
          created++;
        }
      }
      assertThat(created).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void labelsWithControlCharactersAreRefused() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en9"), "evidence_contributor");
    String body =
        new Passkey()
            .prepareRegistration(user.browser())
            .replace("\"test key\"", "\"bad\\u0007label\"");
    HttpResponse<String> response =
        user.browser().post("/api/v1/me/webauthn/credentials", body, Map.of());
    assertThat(response.statusCode()).isEqualTo(400);
  }

  @Test
  void aLabelWithProhibitedDataIsRefusedAndTheRegistrationStaysUsable() {
    Users.SignedIn user = Users.signIn(port, Fixtures.tenant("en10"), "evidence_contributor");
    String body = new Passkey().prepareRegistration(user.browser());
    HttpResponse<String> refused =
        user.browser()
            .post(
                "/api/v1/me/webauthn/credentials",
                body.replace("\"test key\"", "\"4111 1111 " + "1111 1111\""),
                Map.of());
    assertThat(refused.statusCode()).isEqualTo(422);
    assertThat(refused.body()).contains("TEXT_PROHIBITED_DATA").doesNotContain("4111");
    assertThat(user.browser().post("/api/v1/me/webauthn/credentials", body, Map.of()).statusCode())
        .isEqualTo(201);
  }

  private static HttpResponse<String> remove(Browser browser, Passkey key, String credentialId) {
    String header =
        key.approve(browser, "revokeWebAuthnCredential", "webauthn_credential", credentialId, "{}");
    return browser.delete(
        "/api/v1/me/webauthn/credentials/" + credentialId, Map.of("X-Step-Up-Assertion", header));
  }
}
