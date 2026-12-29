package com.psc.core.identityaccess.stepup;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Transaction-bound step-up (ADR-0028 §5, ADR-0032 §3–5; FR-IAM-11 acceptance). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class StepUpVerificationTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant tenant;
  private Users.SignedIn admin;
  private Passkey key;

  @Autowired private NotificationRuns runs;

  @BeforeEach
  void seed() {
    tenant = Fixtures.tenant("su");
    admin = Users.signIn(port, tenant, "org_admin");
    key = new Passkey().enrol(admin.browser());
  }

  private static String grantBody(String email) {
    return "{\"email\":\""
        + email
        + "\",\"kind\":\"member\",\"roles\":[\"readonly_auditor\"],"
        + "\"validTo\":\""
        + OffsetDateTime.now().plusDays(30)
        + "\"}";
  }

  private HttpResponse<String> grant(Browser browser, String body, String header) {
    return browser.post("/api/v1/memberships", body, Map.of("X-Step-Up-Assertion", header));
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  @Test
  void validAssertionApprovesTheOperation() {
    String body = grantBody("a-" + UUID.randomUUID() + "@example.test");
    HttpResponse<String> response =
        grant(
            admin.browser(),
            body,
            key.approve(admin.browser(), "grantMembership", "memberships", "new", body));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action = 'grantMembership'"
                    + " AND outcome = 'success' AND details ->> 'stepUpCredential' IS NOT NULL"
                    + " AND details ->> 'stepUpDigest' = ?"
                    + " AND details ->> 'stepUpAction' = 'grantMembership'",
                tenant.id(),
                Passkey.digest("grantMembership", "memberships", "new", body)))
        .as("audit keeps credential, challenge, action, resource and digest (review M2)")
        .isEqualTo(1);
  }

  @Test
  void replayedAssertionIsRejected() {
    String body = grantBody("r-" + UUID.randomUUID() + "@example.test");
    String header = key.approve(admin.browser(), "grantMembership", "memberships", "new", body);
    assertThat(grant(admin.browser(), body, header).statusCode()).isEqualTo(201);
    HttpResponse<String> replay = grant(admin.browser(), body, header);
    assertThat(replay.statusCode()).isEqualTo(403);
    assertThat(code(replay)).isEqualTo("STEP_UP_INVALID");
  }

  /** Without a signature counter, only the single-use challenge stops a replay. */
  @Test
  void replayIsRejectedEvenWithoutASignatureCounter() {
    Users.SignedIn user = Users.signIn(port, tenant, "org_admin");
    Passkey counterless = Passkey.withoutCounter().enrol(user.browser());
    String body = grantBody("nc-" + UUID.randomUUID() + "@example.test");
    String header =
        counterless.approve(user.browser(), "grantMembership", "memberships", "new", body);
    assertThat(grant(user.browser(), body, header).statusCode()).isEqualTo(201);
    HttpResponse<String> replay = grant(user.browser(), body, header);
    assertThat(code(replay)).isEqualTo("STEP_UP_INVALID");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.webauthn_credential WHERE user_id = ? AND status = 'active'",
                Fixtures.userId(tenant, user.subject())))
        .as("a rejected replay does not suspend the key")
        .isEqualTo(1);
  }

  @Test
  void changedBodyIsRejected() {
    String approved = grantBody("approved-" + UUID.randomUUID() + "@example.test");
    String header = key.approve(admin.browser(), "grantMembership", "memberships", "new", approved);
    HttpResponse<String> response =
        grant(
            admin.browser(), grantBody("attacker-" + UUID.randomUUID() + "@example.test"), header);
    assertThat(code(response)).isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void assertionForAnotherActionOrResourceIsRejected() {
    String body = grantBody("x-" + UUID.randomUUID() + "@example.test");
    String otherAction =
        key.approve(
            admin.browser(), "revokeMembership", "membership", UUID.randomUUID().toString(), "{}");
    assertThat(code(grant(admin.browser(), body, otherAction))).isEqualTo("STEP_UP_INVALID");
    String otherResource =
        key.approve(admin.browser(), "grantMembership", "memberships", "other", body);
    assertThat(code(grant(admin.browser(), body, otherResource))).isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void assertionFromAnotherSessionIsRejected() {
    String body = grantBody("s-" + UUID.randomUUID() + "@example.test");
    String header = key.approve(admin.browser(), "grantMembership", "memberships", "new", body);
    // Same user, new session: sign in again with the same subject.
    Browser otherSession = new Browser(port);
    otherSession.login(admin.subject(), Fixtures.claims(tenant, emailOf(admin), true));
    assertThat(code(grant(otherSession, body, header))).isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void anotherUsersKeyCannotSignThisUsersChallenge() {
    Users.SignedIn other = Users.signIn(port, tenant, "org_admin");
    Passkey otherKey = new Passkey().enrol(other.browser());
    String body = grantBody("u-" + UUID.randomUUID() + "@example.test");
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    assertThat(code(grant(admin.browser(), body, otherKey.signIgnoringAllowList(challenge))))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void expiredChallengeIsRejected() {
    String body = grantBody("e-" + UUID.randomUUID() + "@example.test");
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    Fixtures.exec(
        "UPDATE psc.step_up_challenge SET expires_at = now() - interval '1 second' WHERE id = ?",
        UUID.fromString(challenge.path("challengeId").asString()));
    assertThat(code(grant(admin.browser(), body, key.sign(challenge))))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void foreignOriginIsRejected() {
    String body = grantBody("o-" + UUID.randomUUID() + "@example.test");
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    key.setOrigin("https://evil.example");
    assertThat(code(grant(admin.browser(), body, key.sign(challenge))))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void suspendedCredentialIsRejected() {
    Fixtures.exec(
        "UPDATE psc.webauthn_credential SET status = 'suspended' WHERE user_id = ?",
        Fixtures.userId(tenant, admin.subject()));
    assertThat(
            Passkey.challengeResponse(
                    admin.browser(), "grantMembership", "memberships", "new", "{}")
                .statusCode())
        .as("no active credential: no challenge")
        .isEqualTo(403);
  }

  @Test
  void counterRegressionSuspendsTheCredential() {
    Fixtures.exec(
        "UPDATE psc.webauthn_credential SET sign_count = 1000000 WHERE user_id = ?",
        Fixtures.userId(tenant, admin.subject()));
    String body = grantBody("c-" + UUID.randomUUID() + "@example.test");
    String header = key.approve(admin.browser(), "grantMembership", "memberships", "new", body);
    assertThat(code(grant(admin.browser(), body, header))).isEqualTo("STEP_UP_INVALID");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.webauthn_credential WHERE user_id = ? AND status = 'suspended'"
                    + " AND status_reason = 'counter_regression'",
                Fixtures.userId(tenant, admin.subject())))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE tenant_id = ?"
                    + " AND event_type = 'webauthn_credential.suspended'",
                tenant.id()))
        .as("suspension is reported (review L2)")
        .isEqualTo(1);
    runs.events();
    assertThat(Json.read(admin.browser().get("/api/v1/notifications").body()).path("items"))
        .extracting(n -> n.path("kind").asString())
        .containsExactly("key_suspended");
  }

  @Test
  void malformedOrMissingAssertionIsRejected() {
    String body = grantBody("m-" + UUID.randomUUID() + "@example.test");
    assertThat(code(admin.browser().post("/api/v1/memberships", body, Map.of())))
        .isEqualTo("STEP_UP_REQUIRED");
    assertThat(code(grant(admin.browser(), body, "not-base64-json"))).isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void challengesAreIssuedOnlyForKnownActionsTheCallerMayPerform() {
    assertThat(
            Passkey.challengeResponse(admin.browser(), "listOrganizations", "x", "y", "{}")
                .statusCode())
        .isEqualTo(400);
    Browser auditor = Users.signIn(port, tenant, "readonly_auditor").browser();
    new Passkey().enrol(auditor);
    assertThat(
            Passkey.challengeResponse(auditor, "grantMembership", "memberships", "new", "{}")
                .statusCode())
        .isEqualTo(403);
    Browser noKey = Users.signIn(port, tenant, "org_admin").browser();
    HttpResponse<String> none =
        Passkey.challengeResponse(noKey, "grantMembership", "memberships", "new", "{}");
    assertThat(code(none)).isEqualTo("NO_STEP_UP_CREDENTIAL");
  }

  /** Independent implementation of the ADR-0032 §3 encoding. */
  @Test
  void webAuthnChallengeFollowsTheDocumentedEncoding() throws Exception {
    String body = "{\"b\":1,\"a\":\"x\"}";
    String digest = Passkey.digest("grantMembership", "memberships", "new", body);
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    byte[] nonce = Base64.getUrlDecoder().decode(challenge.path("nonce").asString());
    ByteBuffer buffer = ByteBuffer.allocate(512);
    buffer.put("psc-step-up-v1".getBytes(StandardCharsets.US_ASCII));
    for (byte[] part :
        new byte[][] {
          nonce,
          "grantMembership".getBytes(StandardCharsets.UTF_8),
          "memberships".getBytes(StandardCharsets.UTF_8),
          "new".getBytes(StandardCharsets.UTF_8)
        }) {
      buffer.putInt(part.length).put(part);
    }
    buffer.put(HexFormat.of().parseHex(digest));
    byte[] expected =
        MessageDigest.getInstance("SHA-256")
            .digest(java.util.Arrays.copyOf(buffer.array(), buffer.position()));
    assertThat(challenge.path("publicKeyOptions").path("challenge").asString())
        .isEqualTo(Base64.getUrlEncoder().withoutPadding().encodeToString(expected));
    assertThat(challenge.path("publicKeyOptions").path("userVerification").asString())
        .isEqualTo("required");
  }

  @Test
  void crossOriginAssertionIsRejected() {
    String body = grantBody("xo-" + UUID.randomUUID() + "@example.test");
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    assertThat(code(grant(admin.browser(), body, key.signCrossOrigin(challenge))))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void validChallengeSignedWithASuspendedKeyIsRejected() {
    Passkey second = new Passkey();
    assertThat(second.register(admin.browser(), key).statusCode()).isEqualTo(201);
    Fixtures.exec(
        "UPDATE psc.webauthn_credential SET status = 'suspended' WHERE user_id = ? AND label = 'test key'"
            + " AND id = (SELECT id FROM psc.webauthn_credential WHERE user_id = ? ORDER BY created_at DESC LIMIT 1)",
        Fixtures.userId(tenant, admin.subject()),
        Fixtures.userId(tenant, admin.subject()));
    String body = grantBody("sk-" + UUID.randomUUID() + "@example.test");
    JsonNode challenge =
        Passkey.challenge(admin.browser(), "grantMembership", "memberships", "new", body);
    assertThat(code(grant(admin.browser(), body, second.signIgnoringAllowList(challenge))))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void openChallengesAreThrottled() {
    int throttled = 0;
    for (int i = 0; i < 22; i++) {
      HttpResponse<String> response =
          Passkey.challengeResponse(
              admin.browser(), "grantMembership", "memberships", "new", "{\"i\":" + i + "}");
      if (response.statusCode() == 429) {
        throttled++;
      }
    }
    assertThat(throttled).isEqualTo(2);
  }

  private static String emailOf(Users.SignedIn user) {
    return user.subject() + "@example.test";
  }
}
