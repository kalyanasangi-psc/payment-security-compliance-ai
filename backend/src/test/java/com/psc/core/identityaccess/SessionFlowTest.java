package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** BFF sign-in, cookies, CSRF, rotation, logout and admission rules (ADR-0009, ADR-0028). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class SessionFlowTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant tenant;
  private String email;
  private String subject;

  @BeforeEach
  void seed() {
    tenant = Fixtures.tenant("sess");
    subject = "user-" + UUID.randomUUID();
    email = subject + "@example.test";
    Fixtures.invite(tenant, email, "member", "org_admin");
  }

  private Browser signedIn() {
    Browser browser = new Browser(port);
    HttpResponse<String> done = browser.login(subject, Fixtures.claims(tenant, email, true));
    assertThat(done.statusCode()).as(done.body()).isEqualTo(302);
    return browser;
  }

  @Test
  void invitedUserSignsInWithHardenedCookie() {
    Browser browser = new Browser(port);
    HttpResponse<String> done = browser.login(subject, Fixtures.claims(tenant, email, true));
    assertThat(done.statusCode()).as(done.body()).isEqualTo(302);
    String cookie =
        done.headers().allValues("Set-Cookie").stream()
            .filter(c -> c.startsWith("__Host-psc-session="))
            .findFirst()
            .orElseThrow();
    assertThat(cookie)
        .contains("HttpOnly")
        .contains("Secure")
        .contains("SameSite=Strict")
        .contains("Path=/");
    HttpResponse<String> me = browser.get("/api/v1/me/memberships");
    assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
    assertThat(Json.read(me.body()).get(0).path("tenantName").asString()).isEqualTo(tenant.name());
  }

  @Test
  void unauthenticatedApiCallsGet401Problem() {
    HttpResponse<String> response = new Browser(port).get("/api/v1/organizations");
    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(v -> assertThat(v).contains("application/problem+json"));
    assertThat(Json.read(response.body()).path("code").asString()).isEqualTo("UNAUTHENTICATED");
  }

  @Test
  void stateChangeWithoutCsrfTokenIsRejected() {
    Browser browser = signedIn();
    HttpResponse<String> response =
        browser.post("/api/v1/organizations", "{\"name\":\"NoCsrf\"}", UUID.randomUUID(), false);
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.organization WHERE tenant_id = ?", tenant.id()))
        .isZero();
  }

  @Test
  void stateChangeWithCsrfTokenSucceeds() {
    Browser browser = signedIn();
    HttpResponse<String> response =
        browser.post("/api/v1/organizations", "{\"name\":\"WithCsrf\"}");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
  }

  @Test
  void refreshRotatesSessionIdAndCsrfToken() {
    Browser browser = signedIn();
    String before = browser.session().orElseThrow();
    String csrfBefore = browser.csrfToken();
    HttpResponse<String> response = browser.post("/api/v1/auth/refresh", "");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    assertThat(browser.session()).isPresent().get().isNotEqualTo(before);
    browser.forgetCsrf();
    assertThat(browser.csrfToken()).isNotEqualTo(csrfBefore);
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(200);
  }

  @Test
  void signingInAgainReplacesAnExistingSession() {
    Browser browser = signedIn();
    String first = browser.session().orElseThrow();
    Tenant other = Fixtures.tenant("second");
    String otherEmail = "second-" + UUID.randomUUID() + "@example.test";
    Fixtures.invite(other, otherEmail, "member", "org_admin");
    assertThat(
            browser
                .login("second-" + UUID.randomUUID(), Fixtures.claims(other, otherEmail, true))
                .statusCode())
        .isEqualTo(302);
    assertThat(browser.session()).isPresent().get().isNotEqualTo(first);
    assertThat(browser.get("/api/v1/me/memberships").body())
        .contains(other.name())
        .doesNotContain(tenant.name());
    Browser old = new Browser(port);
    old.cookies().put("__Host-psc-session", first);
    assertThat(old.get("/api/v1/me/memberships").statusCode())
        .as("the previous session id no longer authenticates")
        .isEqualTo(401);
  }

  @Test
  void authorizationRequestUsesPkceAndNonce() {
    String location = new Browser(port).startLogin();
    assertThat(location)
        .contains("code_challenge=")
        .contains("code_challenge_method=S256")
        .contains("nonce=")
        .contains("state=");
  }

  @Test
  void callbackWithoutBindingCookieFailsAndIsNotAudited() {
    Browser browser = new Browser(port);
    String callback = browser.authorize(subject, Fixtures.claims(tenant, email, true));
    long platformEventsBefore = Fixtures.count("SELECT count(*) FROM psc.platform_audit_event");
    browser.cookies().remove("__Host-psc-login");
    HttpResponse<String> done = browser.callback(callback);
    assertThat(done.statusCode()).isEqualTo(401);
    assertThat(browser.session()).isEmpty();
    assertThat(Fixtures.count("SELECT count(*) FROM psc.platform_audit_event"))
        .as("anonymous callback noise is not written to the audit table")
        .isEqualTo(platformEventsBefore);
  }

  @Test
  void callbackWithAnotherBrowsersBindingCookieFails() {
    Browser victim = new Browser(port);
    String callback = victim.authorize(subject, Fixtures.claims(tenant, email, true));
    Browser attacker = new Browser(port);
    attacker.startLogin();
    assertThat(attacker.callback(callback).statusCode()).isEqualTo(401);
  }

  @Test
  void loginRequestIsSingleUse() {
    Browser browser = new Browser(port);
    String callback = browser.authorize(subject, Fixtures.claims(tenant, email, true));
    String binding = browser.cookies().get("__Host-psc-login");
    assertThat(browser.callback(callback).statusCode()).isEqualTo(302);
    Browser replay = new Browser(port);
    replay.cookies().put("__Host-psc-login", binding);
    assertThat(replay.callback(callback).statusCode()).isEqualTo(401);
  }

  @Test
  void expiredLoginRequestFails() {
    Browser browser = new Browser(port);
    String callback = browser.authorize(subject, Fixtures.claims(tenant, email, true));
    // Only this browser's request (found by its binding cookie's hash): expiring every row broke
    // logins of other tests in flight.
    String binding = browser.cookies().get("__Host-psc-login");
    String ownRequest = " WHERE binding_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')";
    assertThat(Fixtures.count("SELECT count(*) FROM psc.oauth_login_request" + ownRequest, binding))
        .isEqualTo(1);
    Fixtures.exec(
        "UPDATE psc.oauth_login_request SET expires_at = now() - interval '1 second'" + ownRequest,
        binding);
    assertThat(browser.callback(callback).statusCode()).isEqualTo(401);
  }

  @Test
  void switchingToOwnHomeMembershipRotatesTheSession() {
    Browser browser = signedIn();
    String before = browser.session().orElseThrow();
    String home =
        Json.read(browser.get("/api/v1/me/memberships").body())
            .get(0)
            .path("membershipId")
            .asString();
    HttpResponse<String> response =
        browser.post("/api/v1/auth/active-membership", "{\"membershipId\":\"" + home + "\"}");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    assertThat(browser.session()).isPresent().get().isNotEqualTo(before);
    assertThat(browser.get("/api/v1/organizations").statusCode()).isEqualTo(200);
  }

  @Test
  void suspendedTenantEndsTheSession() {
    Browser browser = signedIn();
    Fixtures.suspend(tenant);
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }

  @Test
  void logoutRevokesTheSession() {
    Browser browser = signedIn();
    String stolen = browser.session().orElseThrow();
    assertThat(browser.post("/api/v1/auth/logout", "").statusCode()).isEqualTo(204);
    Browser replay = new Browser(port);
    replay.cookies().put("__Host-psc-session", stolen);
    assertThat(replay.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }

  @Test
  void uninvitedUserIsDenied() {
    Browser browser = new Browser(port);
    HttpResponse<String> done =
        browser.login(
            "stranger-" + UUID.randomUUID(), Fixtures.claims(tenant, "nobody@example.test", true));
    assertThat(done.statusCode()).as(done.body()).isEqualTo(403);
    assertThat(Json.read(done.body()).path("code").asString()).isEqualTo("LOGIN_DENIED");
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }

  @Test
  void unverifiedEmailIsDenied() {
    HttpResponse<String> done =
        new Browser(port).login(subject, Fixtures.claims(tenant, email, false));
    assertThat(done.statusCode()).isEqualTo(403);
  }

  @Test
  void unknownIdentityProviderIsDenied() {
    HttpResponse<String> done =
        new Browser(port)
            .login(
                subject,
                "{\"idp\":\"no-such-idp\",\"email\":\"" + email + "\",\"email_verified\":true}");
    assertThat(done.statusCode()).isEqualTo(403);
  }

  @Test
  void sameEmailFromAnotherIdpIsNotLinked() {
    signedIn();
    Tenant other = Fixtures.tenant("other");
    HttpResponse<String> done =
        new Browser(port).login(subject, Fixtures.claims(other, email, true));
    assertThat(done.statusCode()).isEqualTo(403);
  }

  @Test
  void invitationBoundToAnotherIdpCannotBeUsed() {
    Tenant other = Fixtures.tenant("foreign");
    String invited = "bound-" + UUID.randomUUID() + "@example.test";
    Fixtures.invite(tenant, other.idpId(), invited, "member", "org_admin");
    HttpResponse<String> done =
        new Browser(port).login("s-" + UUID.randomUUID(), Fixtures.claims(tenant, invited, true));
    assertThat(done.statusCode()).isEqualTo(403);
  }

  @Test
  void forgedTenantAndRoleClaimsAreIgnored() {
    Tenant victim = Fixtures.tenant("victim");
    Browser browser = new Browser(port);
    String claims =
        "{\"idp\":\""
            + tenant.idpKey()
            + "\",\"email\":\""
            + email
            + "\",\"email_verified\":true,\"tenant_id\":\""
            + victim.id()
            + "\",\"custom:tenant\":\""
            + victim.id()
            + "\",\"roles\":[\"platform_admin\"]}";
    assertThat(browser.login(subject, claims).statusCode()).isEqualTo(302);
    HttpResponse<String> me = browser.get("/api/v1/me/memberships");
    assertThat(Json.read(me.body())).hasSize(1);
    assertThat(Json.read(me.body()).get(0).path("tenantName").asString()).isEqualTo(tenant.name());
    assertThat(Json.read(me.body()).get(0).path("roles").toString())
        .doesNotContain("platform_admin");
  }

  @Test
  void revokedMembershipEndsTheSessionImmediately() {
    Browser browser = signedIn();
    Fixtures.revokeAll(Fixtures.userId(tenant, subject));
    assertThat(browser.get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }

  @Test
  void enteringNonHomeTenantRequiresStepUp() {
    Browser browser = signedIn();
    Tenant guest = Fixtures.tenant("guest");
    UUID membership =
        Fixtures.guestMembership(guest, Fixtures.userId(tenant, subject), "external_assessor");
    HttpResponse<String> response =
        browser.post("/api/v1/auth/active-membership", "{\"membershipId\":\"" + membership + "\"}");
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(Json.read(response.body()).path("code").asString()).isEqualTo("STEP_UP_REQUIRED");
  }

  @Test
  void switchingToSomeoneElsesMembershipIs404() {
    Browser browser = signedIn();
    HttpResponse<String> response =
        browser.post(
            "/api/v1/auth/active-membership", "{\"membershipId\":\"" + UUID.randomUUID() + "\"}");
    assertThat(response.statusCode()).isEqualTo(404);
  }

  @Test
  void membershipGrantAndRevokeRequireStepUp() {
    Browser browser = signedIn();
    HttpResponse<String> grant =
        browser.post(
            "/api/v1/memberships",
            "{\"email\":\"a@example.test\",\"kind\":\"member\",\"roles\":[\"org_admin\"],"
                + "\"validTo\":null}");
    assertThat(grant.statusCode()).isEqualTo(403);
    assertThat(Json.read(grant.body()).path("code").asString()).isEqualTo("STEP_UP_REQUIRED");
    HttpResponse<String> revoke = browser.delete("/api/v1/memberships/" + UUID.randomUUID());
    assertThat(Json.read(revoke.body()).path("code").asString()).isEqualTo("STEP_UP_REQUIRED");
  }

  @Test
  void sessionTableHoldsNoTokensOrEmail() {
    Browser browser = signedIn();
    // Only this browser's session (cookie = base64 of the session id): scanning every session row
    // for three bytes made the check fail by chance as other tests filled the table.
    String sessionId =
        new String(
            java.util.Base64.getDecoder().decode(browser.cookies().get("__Host-psc-session")),
            java.nio.charset.StandardCharsets.US_ASCII);
    String mine =
        "SELECT count(*) FROM psc.spring_session_attributes a JOIN psc.spring_session s"
            + " ON s.primary_id = a.session_primary_id WHERE s.session_id = ?";
    assertThat(Fixtures.count(mine, sessionId)).as("the session has attributes").isPositive();
    assertThat(
            Fixtures.count(
                mine + " AND position(convert_to(?, 'UTF8') in a.attribute_bytes) > 0",
                sessionId,
                email))
        .isZero();
    // A compact JWT (JWS or JWE) starts with a base64url JSON header and a dot.
    assertThat(
            Fixtures.count(
                mine + " AND encode(a.attribute_bytes, 'escape') ~ 'eyJ[A-Za-z0-9_-]{8,}[.]'",
                sessionId))
        .as("no JWT in session attributes")
        .isZero();
  }
}
