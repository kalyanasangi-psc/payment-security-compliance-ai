package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Value;

/**
 * FR-IAM-02 permission-matrix test: every customer-tenant role against every implemented tenant
 * endpoint. The expected table below is an independent copy of the approved matrix (not read from
 * the production code), so a change to {@code Action} without a matching change here fails.
 */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RolePermissionMatrixTest extends IntegrationTest {

  private static final List<String> ROLES =
      List.of(
          "org_admin",
          "compliance_manager",
          "security_manager",
          "product_owner",
          "evidence_contributor",
          "security_tester",
          "internal_assessor",
          "external_assessor",
          "lab_reviewer",
          "readonly_auditor");

  private static final Set<String> ALL = Set.copyOf(ROLES);

  /** Expected allowed roles per operation (approved matrix, increment 1.2). */
  private static final Map<String, Set<String>> EXPECTED =
      Map.of(
          "listOrganizations",
          ALL,
          "createOrganization",
          Set.of("org_admin"),
          "listProducts",
          ALL,
          "createProduct",
          Set.of("org_admin", "compliance_manager"),
          "listEnvironments",
          ALL,
          "createEnvironment",
          Set.of("org_admin", "compliance_manager", "product_owner", "security_manager"),
          "listTenantMemberships",
          Set.of("org_admin", "compliance_manager", "readonly_auditor"),
          "listAuditEvents",
          Set.of("org_admin", "compliance_manager", "security_manager", "readonly_auditor"),
          "listEntitledPacks",
          ALL);

  @Value("${local.server.port}")
  private int port;

  private Tenant tenant;
  private String org;
  private String product;

  @BeforeAll
  void seed() {
    tenant = Fixtures.tenant("matrix");
    Browser admin = Users.signIn(port, tenant, "org_admin").browser();
    org =
        Json.read(admin.post("/api/v1/organizations", "{\"name\":\"M\"}").body())
            .path("organizationId")
            .asString();
    product =
        Json.read(
                admin.post("/api/v1/organizations/" + org + "/products", "{\"name\":\"P\"}").body())
            .path("productId")
            .asString();
  }

  /** M5: everybody has their own notices; invitations name people outside the company. */
  @Test
  void noticesAreForEveryRoleAndInvitationsForAdministrators() {
    for (String role : ROLES) {
      Browser browser = Users.signIn(port, tenant, role).browser();
      for (String path :
          List.of(
              "/api/v1/notifications",
              "/api/v1/notifications/unread",
              "/api/v1/notification-preferences")) {
        assertThat(browser.get(path).statusCode()).as(role + " " + path).isEqualTo(200);
      }
      assertThat(browser.get("/api/v1/invitations").statusCode())
          .as(role)
          .isEqualTo("org_admin".equals(role) ? 200 : 403);
    }
  }

  @Test
  void eachRoleCanCallExactlyItsAllowedOperations() {
    Map<String, Function<Browser, Integer>> calls =
        Map.of(
            "listOrganizations", b -> b.get("/api/v1/organizations").statusCode(),
            "createOrganization",
                b ->
                    b.post(
                            "/api/v1/organizations",
                            "{\"name\":\"" + java.util.UUID.randomUUID() + "\"}")
                        .statusCode(),
            "listProducts", b -> b.get("/api/v1/organizations/" + org + "/products").statusCode(),
            "createProduct",
                b ->
                    b.post(
                            "/api/v1/organizations/" + org + "/products",
                            "{\"name\":\"" + java.util.UUID.randomUUID() + "\"}")
                        .statusCode(),
            "listEnvironments",
                b -> b.get("/api/v1/products/" + product + "/environments").statusCode(),
            "createEnvironment",
                b ->
                    b.post(
                            "/api/v1/products/" + product + "/environments",
                            "{\"name\":\"" + java.util.UUID.randomUUID() + "\",\"kind\":\"test\"}")
                        .statusCode(),
            "listTenantMemberships", b -> b.get("/api/v1/memberships").statusCode(),
            "listAuditEvents", b -> b.get("/api/v1/audit-events").statusCode(),
            "listEntitledPacks", b -> b.get("/api/v1/packs").statusCode());
    List<String> mismatches = new ArrayList<>();
    for (String role : ROLES) {
      Browser browser = Users.signIn(port, tenant, role).browser();
      for (Map.Entry<String, Function<Browser, Integer>> call : calls.entrySet()) {
        int status = call.getValue().apply(browser);
        boolean allowed = status == 200 || status == 201;
        boolean expected = EXPECTED.get(call.getKey()).contains(role);
        if (allowed != expected || (!allowed && status != 403)) {
          mismatches.add(role + " " + call.getKey() + " -> " + status);
        }
      }
    }
    assertThat(mismatches).isEmpty();
  }
}
