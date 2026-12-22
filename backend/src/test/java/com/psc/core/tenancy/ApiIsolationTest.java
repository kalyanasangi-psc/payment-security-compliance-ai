package com.psc.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Inter- and intra-tenant isolation through every implemented tenancy endpoint. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class ApiIsolationTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant tenantA;
  private Browser adminA;
  private Browser adminB;
  private String orgA;
  private String productA;

  @BeforeEach
  void seed() {
    tenantA = Fixtures.tenant("isoa");
    Tenant tenantB = Fixtures.tenant("isob");
    adminA = Users.signIn(port, tenantA, "org_admin").browser();
    adminB = Users.signIn(port, tenantB, "org_admin").browser();
    orgA =
        created(adminA.post("/api/v1/organizations", "{\"name\":\"Acme\"}"), "Organization")
            .path("organizationId")
            .asString();
    productA =
        created(
                adminA.post("/api/v1/organizations/" + orgA + "/products", "{\"name\":\"Pay\"}"),
                "Product")
            .path("productId")
            .asString();
    created(
        adminA.post(
            "/api/v1/products/" + productA + "/environments",
            "{\"name\":\"Prod\",\"kind\":\"production\"}"),
        "Environment");
  }

  private static JsonNode created(HttpResponse<String> response, String schema) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid(schema, body);
    return body;
  }

  @Test
  void ownerSeesItsObjectsAndResponsesMatchTheContract() {
    HttpResponse<String> orgs = adminA.get("/api/v1/organizations");
    assertThat(orgs.statusCode()).isEqualTo(200);
    OpenApiSchemas.assertValidResponse("listOrganizations", "200", Json.read(orgs.body()));
    assertThat(orgs.body()).contains(orgA);
    HttpResponse<String> products = adminA.get("/api/v1/organizations/" + orgA + "/products");
    OpenApiSchemas.assertValid("ProductPage", Json.read(products.body()));
    HttpResponse<String> envs = adminA.get("/api/v1/products/" + productA + "/environments");
    OpenApiSchemas.assertValidResponse("listEnvironments", "200", Json.read(envs.body()));
    assertThat(Json.read(envs.body())).hasSize(1);
  }

  @Test
  void otherTenantSeesNothingAndGets404() {
    assertThat(adminB.get("/api/v1/organizations").body()).doesNotContain(orgA);
    assertThat(adminB.get("/api/v1/organizations/" + orgA + "/products").statusCode())
        .isEqualTo(404);
    assertThat(adminB.get("/api/v1/products/" + productA + "/environments").statusCode())
        .isEqualTo(404);
    assertThat(
            adminB
                .post("/api/v1/organizations/" + orgA + "/products", "{\"name\":\"X\"}")
                .statusCode())
        .isEqualTo(404);
    HttpResponse<String> foreignEnvironment =
        adminB.post(
            "/api/v1/products/" + productA + "/environments", "{\"name\":\"X\",\"kind\":\"test\"}");
    assertThat(foreignEnvironment.statusCode()).as(foreignEnvironment.body()).isEqualTo(404);
    assertThat(adminB.get("/api/v1/memberships").body()).doesNotContain(tenantA.id().toString());
    assertThat(adminB.get("/api/v1/audit-events").body()).doesNotContain(orgA);
  }

  @Test
  void rolesAreEnforced() {
    Browser auditor = Users.signIn(port, tenantA, "readonly_auditor").browser();
    assertThat(auditor.get("/api/v1/organizations").statusCode()).isEqualTo(200);
    assertThat(auditor.get("/api/v1/audit-events").statusCode()).isEqualTo(200);
    HttpResponse<String> create = auditor.post("/api/v1/organizations", "{\"name\":\"Nope\"}");
    assertThat(create.statusCode()).isEqualTo(403);
    OpenApiSchemas.assertValid("Problem", Json.read(create.body()));
    Browser contributor = Users.signIn(port, tenantA, "evidence_contributor").browser();
    assertThat(contributor.get("/api/v1/audit-events").statusCode()).isEqualTo(403);
    assertThat(contributor.get("/api/v1/memberships").statusCode()).isEqualTo(403);
  }

  @Test
  void unknownRoleCodesGrantNothing() {
    Browser odd = Users.signIn(port, tenantA, "superuser").browser();
    assertThat(odd.get("/api/v1/organizations").statusCode()).isEqualTo(403);
  }

  @Test
  void productScopedMemberSeesOnlyItsProducts() {
    UUID otherProduct =
        UUID.fromString(
            Json.read(
                    adminA
                        .post("/api/v1/organizations/" + orgA + "/products", "{\"name\":\"Other\"}")
                        .body())
                .path("productId")
                .asString());
    Users.SignedIn scoped = Users.signIn(port, tenantA, "product_owner");
    Fixtures.scopeToProducts(Fixtures.userId(tenantA, scoped.subject()), productA);
    Browser browser = scoped.browser();
    String products = browser.get("/api/v1/organizations/" + orgA + "/products").body();
    assertThat(products).contains(productA).doesNotContain(otherProduct.toString());
    assertThat(browser.get("/api/v1/products/" + otherProduct + "/environments").statusCode())
        .isEqualTo(404);
    assertThat(browser.get("/api/v1/products/" + productA + "/environments").statusCode())
        .isEqualTo(200);
    assertThat(browser.post("/api/v1/organizations", "{\"name\":\"Scoped\"}").statusCode())
        .isEqualTo(403);
  }

  @Test
  void productScopedAuditorCannotListTenantWideAuditOrMembers() {
    Users.SignedIn scoped = Users.signIn(port, tenantA, "readonly_auditor", "security_manager");
    Fixtures.scopeToProducts(Fixtures.userId(tenantA, scoped.subject()), productA);
    HttpResponse<String> audit = scoped.browser().get("/api/v1/audit-events");
    assertThat(audit.statusCode()).isEqualTo(403);
    assertThat(Json.read(audit.body()).path("code").asString()).isEqualTo("SCOPE_TOO_NARROW");
    assertThat(scoped.browser().get("/api/v1/memberships").statusCode()).isEqualTo(403);
  }

  @Test
  void idempotencyKeyReplaysAndRejectsReuse() {
    UUID key = UUID.randomUUID();
    HttpResponse<String> first =
        adminA.post("/api/v1/organizations", "{\"name\":\"Once\"}", key, true);
    HttpResponse<String> again =
        adminA.post("/api/v1/organizations", "{\"name\":\"Once\"}", key, true);
    assertThat(first.statusCode()).isEqualTo(201);
    assertThat(again.statusCode()).isEqualTo(201);
    assertThat(Json.read(again.body())).isEqualTo(Json.read(first.body()));
    HttpResponse<String> reuse =
        adminA.post("/api/v1/organizations", "{\"name\":\"Other\"}", key, true);
    assertThat(reuse.statusCode()).isEqualTo(422);
    HttpResponse<String> otherTenant =
        adminB.post("/api/v1/organizations", "{\"name\":\"Once\"}", key, true);
    assertThat(otherTenant.statusCode()).as("key is tenant/principal scoped").isEqualTo(201);
    assertThat(Json.read(otherTenant.body())).isNotEqualTo(Json.read(first.body()));
  }

  @Test
  void invalidInputIsRejectedWithProblem() {
    HttpResponse<String> tooLong =
        adminA.post("/api/v1/organizations", "{\"name\":\"" + "x".repeat(201) + "\"}");
    assertThat(tooLong.statusCode()).isEqualTo(400);
    HttpResponse<String> extra =
        adminA.post(
            "/api/v1/products/" + productA + "/environments", "{\"name\":\"E\",\"kind\":\"lab\"}");
    assertThat(extra.statusCode()).isEqualTo(400);
    assertThat(adminA.get("/api/v1/organizations?cursor=@@@@").statusCode()).isEqualTo(400);
    assertThat(adminA.get("/api/v1/organizations?limit=1000").statusCode()).isEqualTo(400);
    HttpResponse<String> unknownField =
        adminA.post(
            "/api/v1/organizations", "{\"name\":\"U\",\"tenantId\":\"" + UUID.randomUUID() + "\"}");
    assertThat(unknownField.statusCode()).as("additionalProperties: false").isEqualTo(400);
  }
}
