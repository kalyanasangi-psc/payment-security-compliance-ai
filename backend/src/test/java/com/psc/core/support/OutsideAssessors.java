package com.psc.core.support;

import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.Operators.Operator;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Guests of another company, on the path real ones take: invited, accepted, switched over. */
public final class OutsideAssessors {

  private OutsideAssessors() {}

  public static HttpResponse<String> invite(
      Actor admin, String email, Map<String, Object> scope, String kind, String... roles) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("email", email);
    body.put("kind", kind);
    body.put("roles", List.of(roles));
    if (scope != null) {
      body.put("scope", scope);
    }
    body.put("validTo", OffsetDateTime.now().plusDays(30).toString());
    String json = Passkey.json().writeValueAsString(body);
    return admin
        .browser()
        .post(
            "/api/v1/memberships",
            json,
            Map.of(
                "X-Step-Up-Assertion",
                admin
                    .key()
                    .approve(admin.browser(), "grantMembership", "memberships", "new", json)));
  }

  /** Signed in to the world's company, limited to these assessments (none: not limited). */
  public static Actor guest(AssessmentWorld world, String... assessmentIds) {
    Tenant firm = Fixtures.tenant("firm");
    Users.SignedIn person = Users.signIn(world.port, firm, "org_admin");
    HttpResponse<String> invited =
        invite(
            world.admin,
            person.subject() + "@example.test",
            assessmentIds.length == 0 ? null : Map.of("assessmentIds", List.of(assessmentIds)),
            "external_assessor",
            "external_assessor");
    assertThat(invited.statusCode()).as(invited.body()).isEqualTo(201);
    Browser browser = person.browser();
    Passkey key = new Passkey().enrol(browser);
    var invitation = ok(browser.get("/api/v1/me/invitations")).get(0);
    assertThat(invitation.path("assessmentCount").asInt()).isEqualTo(assessmentIds.length);
    String id = invitation.path("invitationId").asString();
    HttpResponse<String> accepted =
        browser.post(
            "/api/v1/me/invitations/" + id + "/acceptance",
            "{}",
            Map.of(
                "X-Step-Up-Assertion",
                key.approve(browser, "acceptInvitation", "invitation", id, "{}")));
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
    String membership = Json.read(accepted.body()).path("membershipId").asString();
    String body = "{\"membershipId\":\"" + membership + "\"}";
    HttpResponse<String> switched =
        browser.post(
            "/api/v1/auth/active-membership",
            body,
            Map.of(
                "X-Step-Up-Assertion",
                key.approve(browser, "switchActiveMembership", "membership", membership, body)));
    assertThat(switched.statusCode()).as(switched.body()).isEqualTo(204);
    browser.forgetCsrf();
    return new Actor(browser, key, Fixtures.userId(firm, person.subject()));
  }

  public static String qualification(UUID user, String packId, LocalDate until) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("userId", user);
    body.put("packId", packId);
    body.put("qualification", "Sample qualified assessor");
    body.put("sample", true);
    body.put("verifiedUntil", until.toString());
    body.put("evidenceNote", "Invented listing, for tests only.");
    return Passkey.json().writeValueAsString(body);
  }

  public static HttpResponse<String> requestQualification(Operator by, String body) {
    return Operators.stepUpPost(
        by,
        "/api/v1/admin/assessor-verifications",
        "adminRecordAssessorVerification",
        "app_user",
        Json.read(body).path("userId").asString(),
        body);
  }

  /** Two operators record it; returns its id. */
  public static String qualify(
      Operator one, Operator two, UUID user, String packId, LocalDate until) {
    HttpResponse<String> requested = requestQualification(one, qualification(user, packId, until));
    assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
    var done =
        ok(
            Operators.decide(
                two, Json.read(requested.body()).path("reviewId").asString(), "approve"));
    assertThat(done.path("status").asString()).as(done.toString()).isEqualTo("approved");
    return done.path("result").path("qualificationId").asString();
  }
}
