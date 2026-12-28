package com.psc.core.identityaccess.stepup;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Membership grants, revocation and guest acceptance with step-up (ADR-0009 rev 3, ADR-0032 §9).
 */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class MembershipGuestTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant host;
  private Users.SignedIn hostAdmin;
  private Passkey hostKey;
  private String hostOrg;

  @BeforeEach
  void seed() {
    host = Fixtures.tenant("host");
    hostAdmin = Users.signIn(port, host, "org_admin");
    hostKey = new Passkey().enrol(hostAdmin.browser());
    hostOrg =
        Json.read(
                hostAdmin.browser().post("/api/v1/organizations", "{\"name\":\"Host Org\"}").body())
            .path("organizationId")
            .asString();
  }

  private HttpResponse<String> grant(String email, String kind, String role, int days) {
    String body =
        "{\"email\":\""
            + email
            + "\",\"kind\":\""
            + kind
            + "\",\"roles\":[\""
            + role
            + "\"],"
            + "\"validTo\":\""
            + OffsetDateTime.now().plusDays(days)
            + "\"}";
    String header =
        hostKey.approve(hostAdmin.browser(), "grantMembership", "memberships", "new", body);
    return hostAdmin
        .browser()
        .post("/api/v1/memberships", body, Map.of("X-Step-Up-Assertion", header));
  }

  @Test
  void grantedMemberJoinsAtNextSignIn() {
    String subject = "m-" + UUID.randomUUID();
    String email = subject + "@example.test";
    assertThat(grant(email, "member", "readonly_auditor", 30).statusCode()).isEqualTo(201);
    Browser member = new Browser(port);
    assertThat(member.login(subject, Fixtures.claims(host, email, true)).statusCode())
        .isEqualTo(302);
    assertThat(member.get("/api/v1/organizations").body()).contains(hostOrg);
  }

  @Test
  void guestAcceptsWithStepUpAndEntersTheHostTenantWithStepUp() {
    Tenant firm = Fixtures.tenant("firm");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    String guestEmail = guest.subject() + "@example.test";
    assertThat(grant(guestEmail, "external_assessor", "external_assessor", 60).statusCode())
        .isEqualTo(201);

    Passkey guestKey = new Passkey().enrol(guest.browser());
    JsonNode invitations = Json.read(guest.browser().get("/api/v1/me/invitations").body());
    assertThat(invitations).hasSize(1);
    String invitationId = invitations.get(0).path("invitationId").asString();

    HttpResponse<String> noStepUp =
        guest
            .browser()
            .post("/api/v1/me/invitations/" + invitationId + "/acceptance", "{}", Map.of());
    assertThat(Json.read(noStepUp.body()).path("code").asString()).isEqualTo("STEP_UP_REQUIRED");
    String accept =
        guestKey.approve(guest.browser(), "acceptInvitation", "invitation", invitationId, "{}");
    HttpResponse<String> accepted =
        guest
            .browser()
            .post(
                "/api/v1/me/invitations/" + invitationId + "/acceptance",
                "{}",
                Map.of("X-Step-Up-Assertion", accept));
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
    String membershipId = Json.read(accepted.body()).path("membershipId").asString();

    // The new membership is listed but not in use before the switch.
    assertThat(activeMemberships(guest.browser())).hasSize(1).doesNotContain(membershipId);
    String switchBody = "{\"membershipId\":\"" + membershipId + "\"}";
    HttpResponse<String> switchNoStepUp =
        guest.browser().post("/api/v1/auth/active-membership", switchBody, Map.of());
    assertThat(Json.read(switchNoStepUp.body()).path("code").asString())
        .isEqualTo("STEP_UP_REQUIRED");
    String enter =
        guestKey.approve(
            guest.browser(), "switchActiveMembership", "membership", membershipId, switchBody);
    HttpResponse<String> switched =
        guest
            .browser()
            .post(
                "/api/v1/auth/active-membership", switchBody, Map.of("X-Step-Up-Assertion", enter));
    assertThat(switched.statusCode()).as(switched.body()).isEqualTo(204);
    guest.browser().forgetCsrf();
    assertThat(guest.browser().get("/api/v1/organizations").body()).contains(hostOrg);
    assertThat(activeMemberships(guest.browser())).containsExactly(membershipId);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action IN"
                    + " ('acceptInvitation', 'switchActiveMembership')",
                host.id()))
        .isEqualTo(2);
  }

  @Test
  void guestInvitationsNeedTheVerifiedMatchingEmail() {
    Tenant firm = Fixtures.tenant("firm2");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    String email = guest.subject() + "@example.test";
    assertThat(grant(email, "external_assessor", "external_assessor", 30).statusCode())
        .isEqualTo(201);
    Passkey guestKey = new Passkey().enrol(guest.browser());
    JsonNode visible = Json.read(guest.browser().get("/api/v1/me/invitations").body());
    assertThat(visible).hasSize(1);
    String invitationId = visible.get(0).path("invitationId").asString();

    // Signed in again where the IdP no longer verifies the email: invitation hidden and refused.
    Browser unverified = new Browser(port);
    unverified.login(guest.subject(), Fixtures.claims(firm, email, false));
    assertThat(Json.read(unverified.get("/api/v1/me/invitations").body())).isEmpty();
    HttpResponse<String> refused =
        unverified.post(
            "/api/v1/me/invitations/" + invitationId + "/acceptance",
            "{}",
            Map.of(
                "X-Step-Up-Assertion",
                guestKey.approve(
                    unverified, "acceptInvitation", "invitation", invitationId, "{}")));
    assertThat(refused.statusCode()).isEqualTo(404);

    // Another user (different email) can neither see nor accept it.
    Users.SignedIn stranger = Users.signIn(port, firm, "org_admin");
    Passkey strangerKey = new Passkey().enrol(stranger.browser());
    assertThat(Json.read(stranger.browser().get("/api/v1/me/invitations").body())).isEmpty();
    HttpResponse<String> stolen =
        stranger
            .browser()
            .post(
                "/api/v1/me/invitations/" + invitationId + "/acceptance",
                "{}",
                Map.of(
                    "X-Step-Up-Assertion",
                    strangerKey.approve(
                        stranger.browser(), "acceptInvitation", "invitation", invitationId, "{}")));
    assertThat(stolen.statusCode()).isEqualTo(404);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.invitation WHERE id = ? AND accepted_at IS NULL",
                UUID.fromString(invitationId)))
        .isEqualTo(1);
  }

  @Test
  void revokedGuestLosesAccessImmediately() {
    Tenant firm = Fixtures.tenant("firm3");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    grant(guest.subject() + "@example.test", "external_assessor", "external_assessor", 30);
    Passkey guestKey = new Passkey().enrol(guest.browser());
    String invitationId =
        Json.read(guest.browser().get("/api/v1/me/invitations").body())
            .get(0)
            .path("invitationId")
            .asString();
    String membershipId =
        Json.read(
                guest
                    .browser()
                    .post(
                        "/api/v1/me/invitations/" + invitationId + "/acceptance",
                        "{}",
                        Map.of(
                            "X-Step-Up-Assertion",
                            guestKey.approve(
                                guest.browser(),
                                "acceptInvitation",
                                "invitation",
                                invitationId,
                                "{}")))
                    .body())
            .path("membershipId")
            .asString();
    String switchBody = "{\"membershipId\":\"" + membershipId + "\"}";
    guest
        .browser()
        .post(
            "/api/v1/auth/active-membership",
            switchBody,
            Map.of(
                "X-Step-Up-Assertion",
                guestKey.approve(
                    guest.browser(),
                    "switchActiveMembership",
                    "membership",
                    membershipId,
                    switchBody)));
    guest.browser().forgetCsrf();
    assertThat(guest.browser().get("/api/v1/organizations").statusCode()).isEqualTo(200);

    String revoke =
        hostKey.approve(hostAdmin.browser(), "revokeMembership", "membership", membershipId, "{}");
    HttpResponse<String> revoked =
        hostAdmin
            .browser()
            .delete("/api/v1/memberships/" + membershipId, Map.of("X-Step-Up-Assertion", revoke));
    assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(204);
    assertThat(guest.browser().get("/api/v1/organizations").statusCode()).isEqualTo(401);
  }

  @Test
  void separationOfDutiesAndLimitsAreEnforced() {
    HttpResponse<String> self =
        grant(hostAdmin.subject() + "@example.test", "member", "org_admin", 30);
    assertThat(Json.read(self.body()).path("code").asString()).isEqualTo("SELF_GRANT");
    HttpResponse<String> tooLong =
        grant(
            "long-" + UUID.randomUUID() + "@example.test",
            "external_assessor",
            "external_assessor",
            100);
    assertThat(Json.read(tooLong.body()).path("code").asString()).isEqualTo("INVALID_VALID_TO");
    HttpResponse<String> wrongRole =
        grant("role-" + UUID.randomUUID() + "@example.test", "external_assessor", "org_admin", 30);
    assertThat(Json.read(wrongRole.body()).path("code").asString()).isEqualTo("ROLE_NOT_ALLOWED");

    String ownMembership =
        Json.read(hostAdmin.browser().get("/api/v1/me/memberships").body())
            .get(0)
            .path("membershipId")
            .asString();
    HttpResponse<String> selfRevoke =
        hostAdmin
            .browser()
            .delete(
                "/api/v1/memberships/" + ownMembership,
                Map.of(
                    "X-Step-Up-Assertion",
                    hostKey.approve(
                        hostAdmin.browser(),
                        "revokeMembership",
                        "membership",
                        ownMembership,
                        "{}")));
    assertThat(Json.read(selfRevoke.body()).path("code").asString()).isEqualTo("SELF_REVOKE");
  }

  private static java.util.List<String> activeMemberships(Browser browser) {
    java.util.List<String> active = new java.util.ArrayList<>();
    for (var m : Json.read(browser.get("/api/v1/me/memberships").body())) {
      OpenApiSchemas.assertValid("Membership", m);
      if (m.path("active").asBoolean()) {
        active.add(m.path("membershipId").asString());
      }
    }
    return active;
  }

  @Test
  void anotherAdministratorCanBeRevokedAndLosesTheSession() {
    Users.SignedIn second = Users.signIn(port, host, "org_admin");
    String secondMembership =
        Json.read(second.browser().get("/api/v1/me/memberships").body())
            .get(0)
            .path("membershipId")
            .asString();
    HttpResponse<String> revoked =
        hostAdmin
            .browser()
            .delete(
                "/api/v1/memberships/" + secondMembership,
                Map.of(
                    "X-Step-Up-Assertion",
                    hostKey.approve(
                        hostAdmin.browser(),
                        "revokeMembership",
                        "membership",
                        secondMembership,
                        "{}")));
    assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(204);
    assertThat(second.browser().get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE tenant_id = ? AND event_type = 'membership.revoked'",
                host.id()))
        .isEqualTo(1);
  }

  /**
   * Accepts a guest invitation for {@code guest} and enters the host tenant; returns membership id.
   */
  private String acceptAndEnter(Users.SignedIn guest, Passkey guestKey) {
    String invitationId =
        Json.read(guest.browser().get("/api/v1/me/invitations").body())
            .get(0)
            .path("invitationId")
            .asString();
    String membershipId =
        Json.read(
                guest
                    .browser()
                    .post(
                        "/api/v1/me/invitations/" + invitationId + "/acceptance",
                        "{}",
                        Map.of(
                            "X-Step-Up-Assertion",
                            guestKey.approve(
                                guest.browser(),
                                "acceptInvitation",
                                "invitation",
                                invitationId,
                                "{}")))
                    .body())
            .path("membershipId")
            .asString();
    String switchBody = "{\"membershipId\":\"" + membershipId + "\"}";
    guest
        .browser()
        .post(
            "/api/v1/auth/active-membership",
            switchBody,
            Map.of(
                "X-Step-Up-Assertion",
                guestKey.approve(
                    guest.browser(),
                    "switchActiveMembership",
                    "membership",
                    membershipId,
                    switchBody)));
    guest.browser().forgetCsrf();
    return membershipId;
  }

  /** Review H2: an IdP whose domain is not verified cannot claim a guest invitation by email. */
  @Test
  void anotherIdpAssertingTheSameEmailCannotClaimTheInvitation() {
    Tenant victimFirm = Fixtures.tenant("vfirm");
    String subject = "auditor-" + UUID.randomUUID();
    String email = subject + "@example.test";
    Fixtures.invite(victimFirm, email, "member", "org_admin");
    assertThat(grant(email, "external_assessor", "external_assessor", 30).statusCode())
        .isEqualTo(201);

    Tenant rogue = Fixtures.tenant("rogue", "rogue.test");
    Fixtures.invite(rogue, email, "member", "org_admin");
    Browser impostor = new Browser(port);
    impostor.login("imp-" + UUID.randomUUID(), Fixtures.claims(rogue, email, true));
    Passkey impostorKey = new Passkey().enrol(impostor);
    assertThat(Json.read(impostor.get("/api/v1/me/invitations").body())).isEmpty();
    String invitationId = invitationIdFor(email);
    HttpResponse<String> stolen =
        impostor.post(
            "/api/v1/me/invitations/" + invitationId + "/acceptance",
            "{}",
            Map.of(
                "X-Step-Up-Assertion",
                impostorKey.approve(
                    impostor, "acceptInvitation", "invitation", invitationId, "{}")));
    assertThat(stolen.statusCode()).isEqualTo(404);

    Browser legitimate = new Browser(port);
    legitimate.login(subject, Fixtures.claims(victimFirm, email, true));
    assertThat(Json.read(legitimate.get("/api/v1/me/invitations").body())).hasSize(1);
  }

  /** Review L6: cancelled invitations and invitations of a since-revoked admin are unusable. */
  @Test
  void cancelledOrOrphanedInvitationsCannotBeAccepted() {
    Tenant firm = Fixtures.tenant("firm4");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    String email = guest.subject() + "@example.test";
    grant(email, "external_assessor", "external_assessor", 30);
    assertThat(Json.read(guest.browser().get("/api/v1/me/invitations").body())).hasSize(1);
    assertThat(
            hostAdmin
                .browser()
                .delete("/api/v1/invitations/" + invitationIdFor(email), Map.of())
                .statusCode())
        .isEqualTo(204);
    assertThat(Json.read(guest.browser().get("/api/v1/me/invitations").body())).isEmpty();

    grant(email, "external_assessor", "external_assessor", 30);
    assertThat(Json.read(guest.browser().get("/api/v1/me/invitations").body())).hasSize(1);
    Fixtures.exec(
        "UPDATE psc.membership SET valid_to = now() WHERE user_id = ?",
        Fixtures.userId(host, hostAdmin.subject()));
    assertThat(Json.read(guest.browser().get("/api/v1/me/invitations").body()))
        .as("approver no longer an active administrator")
        .isEmpty();
  }

  /** Review L6: re-attestation by a new grant re-activates an expired guest membership. */
  @Test
  void expiredGuestMembershipIsReactivatedByANewGrant() {
    Tenant firm = Fixtures.tenant("firm5");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    String email = guest.subject() + "@example.test";
    Passkey guestKey = new Passkey().enrol(guest.browser());
    grant(email, "external_assessor", "external_assessor", 30);
    String first = acceptAndEnter(guest, guestKey);
    Fixtures.exec(
        "UPDATE psc.membership SET valid_to = now() - interval '1 second' WHERE id = ?",
        UUID.fromString(first));
    Browser again = new Browser(port);
    again.login(guest.subject(), Fixtures.claims(firm, email, true));
    Users.SignedIn renewed = new Users.SignedIn(again, guest.subject());
    grant(email, "external_assessor", "readonly_auditor", 30);
    String second = acceptAndEnter(renewed, guestKey);
    assertThat(second).isEqualTo(first);
    assertThat(again.get("/api/v1/organizations").body()).contains(hostOrg);
  }

  /** Review L3: keys and recovery are managed from the home tenant only. */
  @Test
  void securityKeysAreManagedFromTheHomeTenantOnly() {
    Tenant firm = Fixtures.tenant("firm6");
    Users.SignedIn guest = Users.signIn(port, firm, "org_admin");
    Passkey guestKey = new Passkey().enrol(guest.browser());
    grant(guest.subject() + "@example.test", "external_assessor", "external_assessor", 30);
    acceptAndEnter(guest, guestKey);
    HttpResponse<String> register = new Passkey().register(guest.browser(), guestKey);
    assertThat(Json.read(register.body()).path("code").asString()).isEqualTo("SWITCH_TO_HOME");
    HttpResponse<String> recovery =
        guest.browser().post("/api/v1/me/step-up-recovery", "{\"reason\":\"x\"}", Map.of());
    assertThat(Json.read(recovery.body()).path("code").asString()).isEqualTo("SWITCH_TO_HOME");
  }

  private String invitationIdFor(String email) {
    return Fixtures.uuid(
            "SELECT id FROM psc.invitation WHERE tenant_id = ? AND email = ? AND accepted_at IS NULL"
                + " AND cancelled_at IS NULL ORDER BY created_at DESC LIMIT 1",
            host.id(),
            email)
        .toString();
  }
}
