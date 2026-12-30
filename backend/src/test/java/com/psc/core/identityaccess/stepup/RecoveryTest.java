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
import com.psc.pack.schema.PackSchemas;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Lost-key recovery: admin approval, out-of-band check, 24 h cool-down (ADR-0028 §6, TM-48). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class RecoveryTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant tenant;
  private Users.SignedIn admin;
  private Passkey adminKey;
  private Users.SignedIn user;

  @BeforeEach
  void seed() {
    tenant = Fixtures.tenant("rec");
    admin = Users.signIn(port, tenant, "org_admin");
    adminKey = new Passkey().enrol(admin.browser());
    user = Users.signIn(port, tenant, "evidence_contributor");
    new Passkey().enrol(user.browser());
  }

  private String requestRecovery(Browser browser) {
    HttpResponse<String> response =
        browser.post("/api/v1/me/step-up-recovery", "{\"reason\":\"Lost my key\"}", Map.of());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body()).path("recoveryRequestId").asString();
  }

  private HttpResponse<String> decide(
      Users.SignedIn decider, Passkey key, String id, String decision) {
    String body =
        "{\"decision\":\""
            + decision
            + "\",\"outOfBandVerification\":{\"method\":\"video_call\","
            + "\"reference\":\"Video call, badge shown\"}}";
    String header =
        key.approve(decider.browser(), "decideStepUpRecovery", "recovery_request", id, body);
    return decider
        .browser()
        .post(
            "/api/v1/step-up-recovery-requests/" + id + "/decision",
            body,
            Map.of("X-Step-Up-Assertion", header));
  }

  @Test
  void approvedRecoveryWaitsForTheCoolDownThenAllowsOneNewKey() {
    String id = requestRecovery(user.browser());
    assertThat(admin.browser().get("/api/v1/step-up-recovery-requests").body()).contains(id);
    HttpResponse<String> approved = decide(admin, adminKey, id, "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(201);

    UUID userId = Fixtures.userId(tenant, user.subject());
    assertThat(user.browser().get("/api/v1/me/memberships").statusCode())
        .as("sessions revoked on approval")
        .isEqualTo(401);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.webauthn_credential WHERE user_id = ? AND status = 'suspended'",
                userId))
        .isEqualTo(1);

    Browser fresh = new Browser(port);
    fresh.login(user.subject(), Fixtures.claims(tenant, user.subject() + "@example.test", true));
    HttpResponse<String> early = new Passkey().register(fresh);
    assertThat(Json.read(early.body()).path("code").asString()).isEqualTo("ENROLMENT_NOT_ALLOWED");

    // A minute, not a second: the database's clock can be ahead of the one of this machine.
    Fixtures.exec(
        "UPDATE psc.stepup_recovery_request SET eligible_at = now() - interval '1 minute' WHERE id = ?",
        UUID.fromString(id));
    HttpResponse<String> registered = new Passkey().register(fresh);
    assertThat(registered.statusCode()).as(registered.body()).isEqualTo(201);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.stepup_recovery_request WHERE id = ? AND status = 'completed'",
                UUID.fromString(id)))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.webauthn_credential WHERE user_id = ? AND status = 'revoked'"
                    + " AND status_reason = 'recovery_completed'",
                userId))
        .isEqualTo(1);
    HttpResponse<String> another = new Passkey().register(fresh);
    assertThat(Json.read(another.body()).path("code").asString())
        .as("only one key per recovery; more need step-up")
        .isEqualTo("STEP_UP_REQUIRED");
  }

  @Test
  void requesterCannotDecideTheirOwnRecovery() {
    String id = requestRecovery(admin.browser());
    HttpResponse<String> self = decide(admin, adminKey, id, "approve");
    assertThat(self.statusCode()).isEqualTo(403);
    assertThat(Json.read(self.body()).path("code").asString()).isEqualTo("SELF_APPROVAL");
  }

  @Test
  void rejectedRecoveryChangesNothing() {
    String id = requestRecovery(user.browser());
    assertThat(decide(admin, adminKey, id, "reject").statusCode()).isEqualTo(201);
    assertThat(user.browser().get("/api/v1/me/memberships").statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.webauthn_credential WHERE user_id = ? AND status = 'active'",
                Fixtures.userId(tenant, user.subject())))
        .isEqualTo(1);
  }

  @Test
  void usersWithoutAnyKeyRegisterInsteadOfRecovering() {
    Users.SignedIn newcomer = Users.signIn(port, tenant, "evidence_contributor");
    HttpResponse<String> response =
        newcomer.browser().post("/api/v1/me/step-up-recovery", "{\"reason\":\"x\"}", Map.of());
    assertThat(Json.read(response.body()).path("code").asString()).isEqualTo("NO_CREDENTIALS");
  }

  @Test
  void auditAndOutboxRecordTheFlowAndEnvelopesMatchTheSchema() throws Exception {
    String id = requestRecovery(user.browser());
    decide(admin, adminKey, id, "approve");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action IN"
                    + " ('requestStepUpRecovery', 'decideStepUpRecovery') AND outcome = 'success'",
                tenant.id()))
        .isEqualTo(2);
    PackSchemas schemas = new PackSchemas();
    List<String> problems = new ArrayList<>();
    int checked = 0;
    try (Connection c = Fixtures.superuser();
        PreparedStatement s =
            c.prepareStatement("SELECT envelope::text FROM psc.outbox_event WHERE tenant_id = ?")) {
      s.setObject(1, tenant.id());
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          checked++;
          JsonNode envelope = com.psc.pack.json.Json.parse(rs.getString(1));
          schemas
              .validate("common-event", "outbox", envelope)
              .forEach(m -> problems.add(envelope.path("eventType") + ": " + m.message()));
        }
      }
    }
    assertThat(checked).isGreaterThanOrEqualTo(4);
    assertThat(problems).isEmpty();
  }
}
