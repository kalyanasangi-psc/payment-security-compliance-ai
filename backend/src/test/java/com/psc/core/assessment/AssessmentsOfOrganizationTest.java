package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** {@code listAssessments} with {@code organizationId}: the filter, its paging and its 404s. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class AssessmentsOfOrganizationTest extends IntegrationTest {

  private static final String LIST = "/api/v1/assessments?organizationId=";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String organization;
  private String other;
  private String otherProduct;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    organization = organizationOf(world.productId);
    Browser admin = world.admin.browser();
    other =
        created(admin.post("/api/v1/organizations", "{\"name\":\"Other\"}"))
            .path("organizationId")
            .asString();
    otherProduct =
        created(admin.post("/api/v1/organizations/" + other + "/products", "{\"name\":\"O\"}"))
            .path("productId")
            .asString();
  }

  private static String organizationOf(String productId) {
    return Fixtures.text(
        "SELECT organization_id::text FROM psc.product WHERE id = ?::uuid", productId);
  }

  private String assessmentInOther() {
    String environment =
        created(
                world
                    .admin
                    .browser()
                    .post(
                        "/api/v1/products/" + otherProduct + "/environments",
                        "{\"name\":\"Test\",\"kind\":\"test\"}"))
            .path("environmentId")
            .asString();
    return created(
            world
                .manager
                .browser()
                .post(
                    "/api/v1/assessments",
                    "{\"environmentId\":\""
                        + environment
                        + "\",\"packIds\":[\""
                        + world.packId
                        + "\"],\"name\":\"Other\"}"))
        .path("assessmentId")
        .asString();
  }

  private static List<String> ids(JsonNode page) {
    OpenApiSchemas.assertValid("AssessmentPage", page);
    List<String> ids = new ArrayList<>();
    page.path("items").forEach(item -> ids.add(item.path("assessmentId").asString()));
    return ids;
  }

  private static void assertNotFound(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
  }

  @Test
  void onlyTheAssessmentsOfTheOrganizationAreListed() {
    String first = world.createAssessment(world.manager);
    Browser browser = world.manager.browser();
    assertThat(ids(ok(browser.get(LIST + other)))).isEmpty();
    String second = assessmentInOther();
    assertThat(ids(ok(browser.get(LIST + organization)))).containsExactly(first);
    assertThat(ids(ok(browser.get(LIST + other)))).containsExactly(second);
    assertThat(ids(ok(browser.get("/api/v1/assessments"))))
        .containsExactlyInAnyOrder(first, second);
  }

  @Test
  void pagesStayWithinTheOrganization() {
    List<String> mine = new ArrayList<>();
    mine.add(world.createAssessment(world.manager));
    assessmentInOther();
    mine.add(world.createAssessment(world.manager));
    mine.add(world.createAssessment(world.manager));
    Browser browser = world.manager.browser();
    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      JsonNode page =
          ok(
              browser.get(
                  LIST + organization + "&limit=2" + (cursor == null ? "" : "&cursor=" + cursor)));
      seen.addAll(ids(page));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
      pages++;
    } while (cursor != null && pages < 5);
    assertThat(pages).isEqualTo(2);
    assertThat(seen).hasSize(3).containsExactlyInAnyOrderElementsOf(mine);
  }

  @Test
  void anotherTenantsOrganizationIsNotFound() {
    world.createAssessment(world.manager);
    Users.SignedIn outsider = Users.signIn(port, Fixtures.tenant("orgfilter"), "org_admin");
    assertNotFound(outsider.browser().get(LIST + organization));
    assertNotFound(world.manager.browser().get(LIST + UUID.randomUUID()));
    assertThat(world.manager.browser().get(LIST + "not-a-uuid").statusCode()).isEqualTo(400);
  }

  @Test
  void anOrganizationOutsideTheProductScopeIsNotFound() {
    String hidden = world.createAssessment(world.manager);
    String visible = assessmentInOther();
    Users.SignedIn scoped = Users.signIn(port, world.tenant, "compliance_manager");
    Fixtures.scopeToProducts(Fixtures.userId(world.tenant, scoped.subject()), otherProduct);
    assertNotFound(scoped.browser().get(LIST + organization));
    assertThat(ids(ok(scoped.browser().get(LIST + other))))
        .containsExactly(visible)
        .doesNotContain(hidden);
    // A second product of the same organization stays hidden from this member.
    String second =
        created(
                world
                    .admin
                    .browser()
                    .post("/api/v1/organizations/" + other + "/products", "{\"name\":\"Q\"}"))
            .path("productId")
            .asString();
    otherProduct = second;
    String outOfScope = assessmentInOther();
    assertThat(ids(ok(scoped.browser().get(LIST + other)))).doesNotContain(outOfScope);
  }
}
