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
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** Review H1: an org_admin limited to products cannot administer the tenant. */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class ScopedAdministratorTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant tenant;
  private Users.SignedIn wideAdmin;
  private Passkey wideKey;
  private Browser scoped;
  private Passkey scopedKey;
  private String product;

  @BeforeEach
  void seed() {
    tenant = Fixtures.tenant("scadm");
    wideAdmin = Users.signIn(port, tenant, "org_admin");
    wideKey = new Passkey().enrol(wideAdmin.browser());
    String org =
        Json.read(wideAdmin.browser().post("/api/v1/organizations", "{\"name\":\"O\"}").body())
            .path("organizationId")
            .asString();
    product =
        Json.read(
                wideAdmin
                    .browser()
                    .post("/api/v1/organizations/" + org + "/products", "{\"name\":\"P\"}")
                    .body())
            .path("productId")
            .asString();
    Users.SignedIn admin = Users.signIn(port, tenant, "org_admin");
    scopedKey = new Passkey().enrol(admin.browser());
    Fixtures.scopeToProducts(Fixtures.userId(tenant, admin.subject()), product);
    scoped = admin.browser();
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  @Test
  void scopedAdminCannotRequestChallengesForTenantAdministration() {
    for (String action :
        new String[] {"grantMembership", "revokeMembership", "decideStepUpRecovery"}) {
      HttpResponse<String> response = Passkey.challengeResponse(scoped, action, "x", "y", "{}");
      assertThat(code(response)).as(action).isEqualTo("SCOPE_TOO_NARROW");
    }
  }

  @Test
  void scopedAdminCannotGrantRevokeOrHandleRecovery() {
    String body =
        "{\"email\":\"z-"
            + UUID.randomUUID()
            + "@example.test\",\"kind\":\"member\","
            + "\"roles\":[\"org_admin\"],\"validTo\":\""
            + OffsetDateTime.now().plusDays(10)
            + "\"}";
    assertThat(code(scoped.post("/api/v1/memberships", body, Map.of("X-Step-Up-Assertion", "x"))))
        .isEqualTo("SCOPE_TOO_NARROW");
    String wideMembership =
        Json.read(wideAdmin.browser().get("/api/v1/me/memberships").body())
            .get(0)
            .path("membershipId")
            .asString();
    assertThat(
            code(
                scoped.delete(
                    "/api/v1/memberships/" + wideMembership, Map.of("X-Step-Up-Assertion", "x"))))
        .isEqualTo("SCOPE_TOO_NARROW");
    assertThat(code(scoped.get("/api/v1/step-up-recovery-requests"))).isEqualTo("SCOPE_TOO_NARROW");
    assertThat(code(scoped.delete("/api/v1/invitations/" + UUID.randomUUID(), Map.of())))
        .isEqualTo("SCOPE_TOO_NARROW");
  }

  @Test
  void tenantAdministratorsCannotBeGrantedWithAProductScope() {
    String body =
        "{\"email\":\"s-"
            + UUID.randomUUID()
            + "@example.test\",\"kind\":\"member\","
            + "\"roles\":[\"org_admin\"],\"scope\":{\"productIds\":[\""
            + product
            + "\"]},"
            + "\"validTo\":\""
            + OffsetDateTime.now().plusDays(10)
            + "\"}";
    String header =
        wideKey.approve(wideAdmin.browser(), "grantMembership", "memberships", "new", body);
    HttpResponse<String> response =
        wideAdmin
            .browser()
            .post("/api/v1/memberships", body, Map.of("X-Step-Up-Assertion", header));
    assertThat(code(response)).isEqualTo("ADMIN_MUST_BE_TENANT_WIDE");
    assertThat(scopedKey).isNotNull();
  }
}
