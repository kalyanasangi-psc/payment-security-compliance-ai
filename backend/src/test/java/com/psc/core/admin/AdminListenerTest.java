package com.psc.core.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Operators;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Admin listener isolation and workforce sign-in (ADR-0034 §1–3, FR-IAM-09). */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class AdminListenerTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private AdminListener admin;

  @Test
  void operatorsSignInThroughTheWorkforceIssuerWithRolesFromGroups() {
    Operators.Operator op =
        Operators.signIn(admin.port(), Operators.PACK_OPERATORS, "unrelated-group");
    JsonNode me = Json.read(op.browser().get("/api/v1/admin/me").body());
    assertThat(me.path("roles").valueStream().map(JsonNode::asString))
        .containsExactly("pack_operator");
    assertThat(me.path("activeCredentials").asInt()).isEqualTo(1);
    assertThat(op.browser().cookies()).containsKey("__Host-psc-admin");
    assertThat(op.browser().cookies()).doesNotContainKey("__Host-psc-session");
  }

  @Test
  void anIdentityWithoutAMappedGroupIsRefused() {
    Browser browser = Browser.admin(admin.port());
    HttpResponse<String> denied =
        Operators.login(
            browser,
            "op-" + UUID.randomUUID(),
            Operators.claims("x@ops.example.test", List.of("someone-else")));
    assertThat(denied.statusCode()).isEqualTo(403);
    assertThat(Json.read(denied.body()).path("code").asString()).isEqualTo("LOGIN_DENIED");
    assertThat(browser.get("/api/v1/admin/me").statusCode()).isEqualTo(401);
  }

  @Test
  void eachListenerServesOnlyItsOwnPaths() {
    Browser customerSide = new Browser(port);
    Browser adminSide = Browser.admin(admin.port());
    for (String path :
        List.of(
            "/api/v1/admin/me",
            "/api/v1/admin-auth/login",
            "/api/v1/admin-auth/csrf",
            "/api/v1/admin/requests")) {
      assertThat(customerSide.get(path).statusCode()).as("customer port " + path).isEqualTo(404);
    }
    for (String path :
        List.of(
            "/api/v1/auth/login",
            "/api/v1/auth/csrf",
            "/api/v1/organizations",
            "/api/v1/packs",
            "/actuator/health")) {
      assertThat(adminSide.get(path).statusCode()).as("admin port " + path).isEqualTo(404);
    }
  }

  @Test
  void encodedAndCaseVariantsOfAdminPathsStayOnTheAdminListener() {
    Browser customerSide = new Browser(port);
    for (String path :
        List.of(
            "/api/v1/%61dmin/me",
            "/api/v1/admin;x=1/me",
            "/api/v1//admin/me",
            "/API/v1/admin/me",
            "/api/v1/admin",
            "/api/v1/admin-auth")) {
      assertThat(customerSide.get(path).statusCode()).as("customer port " + path).isEqualTo(404);
    }
    assertThat(AdminListener.isAdminPath("/api/v1/%61dmin/me")).isTrue();
    assertThat(AdminListener.isAdminPath("/api/v1/administrators")).isFalse();
  }

  @Test
  void aSessionOfOneListenerNeverWorksOnTheOther() {
    Fixtures.Tenant tenant = Fixtures.tenant("adm");
    Browser user = Users.signIn(port, tenant, "org_admin").browser();
    String customerSession = user.session().orElseThrow();
    // The customer session, presented on the admin port under the admin cookie name.
    Browser forged = Browser.admin(admin.port());
    forged.cookies().put("__Host-psc-admin", customerSession);
    assertThat(forged.get("/api/v1/admin/me").statusCode()).isEqualTo(401);
    // And an operator session presented on the customer port.
    Operators.Operator op = Operators.signIn(admin.port(), Operators.PLATFORM_ADMINS);
    Browser reverse = new Browser(port);
    reverse.cookies().put("__Host-psc-session", op.browser().cookies().get("__Host-psc-admin"));
    assertThat(reverse.get("/api/v1/organizations").statusCode()).isEqualTo(401);
    // Operator sessions live only in the admin store (review 1.3c M1).
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.admin_spring_session WHERE principal_name = ?",
                "operator:" + op.id()))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.spring_session WHERE principal_name LIKE 'operator:%'"))
        .isZero();
    // Both genuine sessions still work: a forged use neither upgrades nor destroys them.
    assertThat(op.browser().get("/api/v1/admin/me").statusCode()).isEqualTo(200);
    assertThat(user.get("/api/v1/organizations").statusCode()).isEqualTo(200);
  }

  @Test
  void operatorsHaveNoTenantContext() {
    Operators.Operator op = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    assertThat(op.browser().get("/api/v1/organizations").statusCode()).isEqualTo(404);
  }
}
