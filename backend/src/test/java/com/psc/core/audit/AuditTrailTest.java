package com.psc.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Users;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Audit events are written for each action and cannot be changed (ADR-0017). */
class AuditTrailTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private AuditLog log;

  @Test
  void actionsAndRefusalsAreAudited() {
    Tenant tenant = Fixtures.tenant("aud");
    Users.SignedIn admin = Users.signIn(port, tenant, "org_admin");
    var created = admin.browser().post("/api/v1/organizations", "{\"name\":\"Audited\"}");
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    admin.browser().post("/api/v1/memberships", "{}");
    Users.SignedIn auditor = Users.signIn(port, tenant, "readonly_auditor");
    auditor.browser().post("/api/v1/organizations", "{\"name\":\"Denied\"}");
    admin.browser().post("/api/v1/auth/logout", "");

    assertThat(events(tenant, "login", "success")).isEqualTo(2);
    assertThat(events(tenant, "createOrganization", "success")).isEqualTo(1);
    assertThat(events(tenant, "createOrganization", "denied")).isEqualTo(1);
    assertThat(events(tenant, "grantMembership", "denied")).isEqualTo(1);
    assertThat(events(tenant, "logout", "success")).isEqualTo(1);

    String body = auditor.browser().get("/api/v1/audit-events?limit=2").body();
    assertThat(Json.read(body).path("items")).hasSize(2);
    assertThat(Json.read(body).path("nextCursor").isString()).isTrue();
  }

  @Test
  void eventsAreFilteredAndNameThePerson() {
    Tenant tenant = Fixtures.tenant("audf");
    Users.SignedIn admin = Users.signIn(port, tenant, "org_admin");
    admin.browser().post("/api/v1/organizations", "{\"name\":\"Filtered\"}");
    Users.SignedIn auditor = Users.signIn(port, tenant, "readonly_auditor");
    auditor.browser().post("/api/v1/organizations", "{\"name\":\"Denied\"}");
    UUID adminId = Fixtures.userId(tenant, admin.subject());

    assertThat(filtered(auditor, "action=createOrganization")).hasSize(2);
    JsonNode one = filtered(auditor, "action=createOrganization&actorUserId=" + adminId);
    assertThat(one).hasSize(1);
    assertThat(one.get(0).path("actor").asString()).isEqualTo(admin.subject() + "@example.test");
    assertThat(filtered(auditor, "action=createOrganization&outcome=denied")).hasSize(1);
    assertThat(filtered(auditor, "action=createOrganization&to=2020-01-01T00:00:00Z")).isEmpty();
    assertThat(filtered(auditor, "action=createOrganization&from=2020-01-01T00:00:00Z")).hasSize(2);
    assertThat(filtered(auditor, "actorUserId=" + UUID.randomUUID())).isEmpty();
    for (String wrong :
        List.of("outcome=x", "action=a%20b", "from=yesterday", "to=-999999-01-01T00:00:00Z")) {
      assertThat(auditor.browser().get("/api/v1/audit-events?" + wrong).statusCode())
          .as(wrong)
          .isEqualTo(400);
    }
  }

  private static JsonNode filtered(Users.SignedIn by, String query) {
    var response = by.browser().get("/api/v1/audit-events?" + query);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValidResponse("listAuditEvents", "200", body);
    return body.path("items");
  }

  @Test
  void deniedLoginIsAudited() {
    Tenant tenant = Fixtures.tenant("audl");
    new com.psc.core.support.Browser(port)
        .login("x-" + UUID.randomUUID(), Fixtures.claims(tenant, "nobody@example.test", true));
    assertThat(events(tenant, "login", "denied")).isEqualTo(1);
  }

  @Test
  void auditRowsCannotBeChangedByAppOrOwner() throws Exception {
    Tenant tenant = Fixtures.tenant("audx");
    Fixtures.exec(
        "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'seed', 'success')",
        tenant.id());
    Fixtures.exec(
        "INSERT INTO psc.platform_audit_event (action, outcome) VALUES ('seed', 'success')");
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      app.createStatement()
          .execute("SELECT set_config('app.tenant_id', '" + tenant.id() + "', true)");
      assertThatThrownBy(
              () -> app.createStatement().executeUpdate("UPDATE audit_event SET action = 'x'"))
          .isInstanceOf(SQLException.class);
      app.rollback();
      app.createStatement()
          .execute("SELECT set_config('app.tenant_id', '" + tenant.id() + "', true)");
      assertThatThrownBy(() -> app.createStatement().executeUpdate("DELETE FROM audit_event"))
          .isInstanceOf(SQLException.class);
      app.rollback();
    }
    try (Connection owner = Fixtures.asOwner()) {
      assertThatThrownBy(
              () -> owner.createStatement().executeUpdate("DELETE FROM psc.platform_audit_event"))
          .hasMessageContaining("insert-only");
      assertThatThrownBy(() -> owner.createStatement().executeUpdate("TRUNCATE psc.audit_event"))
          .hasMessageContaining("insert-only");
    }
    try (Connection superuser = Fixtures.superuser()) {
      assertThatThrownBy(() ->
              superuser.createStatement().executeUpdate("UPDATE psc.audit_event SET action = 'x'"))
          .hasMessageContaining("insert-only");
    }
  }

  @Test
  void theAuditIsTheLastNetForCardDataAndSecrets() {
    Tenant tenant = Fixtures.tenant("audn");
    String password = "Winter" + "2027!";
    String hash = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
    // By chance the digits of this identifier look like a card number; it stays readable.
    String id = "41111111-1111-4111-8111-111111111111";
    Map<String, String> details =
        Map.of(
            "note", "Paid with 4111 1111 " + "1111 1111, password=" + password,
            "sha256", hash,
            "record", id);
    TenantContextHolder.callInTenant(
        tenant.id(),
        () -> {
          log.recordIndependently("net", AuditOutcome.DENIED, "x", id, details);
          return null;
        });
    log.recordPlatform("net-" + tenant.id(), AuditOutcome.DENIED, details);
    for (String kept :
        List.of(
            Fixtures.text(
                "SELECT details::text FROM psc.audit_event WHERE tenant_id = ? AND action = 'net'",
                tenant.id()),
            Fixtures.text(
                "SELECT details::text FROM psc.platform_audit_event WHERE action = ?",
                "net-" + tenant.id()))) {
      assertThat(kept)
          .contains("[REDACTED:pan]", "[REDACTED:password]", hash, id)
          .doesNotContain("4111 1111", password);
    }
  }

  private static long events(Tenant tenant, String action, String outcome) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action = ? AND outcome = ?",
        tenant.id(),
        action,
        outcome);
  }
}
