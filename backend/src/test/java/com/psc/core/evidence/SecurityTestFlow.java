package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.bound;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Steps for planning and permitting security tests (M7, ADR-0022). */
abstract class SecurityTestFlow extends PipelineHttpTest {

  static final String TARGET = "https://practice.psc.test:8443";

  @Autowired EvidenceIntake intake;
  @TempDir Path artifacts;

  AssessmentWorld world;
  Actor admin2;
  Actor security;
  String assessment;

  /** The company, product and pack of a test. */
  AssessmentWorld newWorld() throws Exception {
    return new AssessmentWorld(port, artifacts, "sds-1", PackFixtures::testable);
  }

  @BeforeEach
  void setUp() throws Exception {
    world = newWorld();
    admin2 = world.actor("org_admin");
    security = world.actor("security_manager");
    assessment = world.createAssessment(world.manager);
  }

  // ---------- Steps ----------

  static String in(int days) {
    return Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
  }

  static String planBody(String test, String profile, String target, int rate, int from, int to) {
    return Passkey.json()
        .writeValueAsString(
            body(
                "tests",
                List.of(Map.of("testId", test, "profileId", profile)),
                "targets",
                List.of(target),
                "window",
                Map.of("notBefore", in(from), "notAfter", in(to)),
                "limits",
                Map.of("requestsPerSecond", rate, "maxRequests", 500, "maxMinutes", 10)));
  }

  static String planBody(int rate) {
    return planBody("SDS-T-TLS", "tls-default", TARGET, rate, -1, 7);
  }

  HttpResponse<String> create(Actor by, String json) {
    return by.browser().post("/api/v1/assessments/" + assessment + "/test-plans", json);
  }

  JsonNode created() {
    JsonNode plan = status(create(world.manager, planBody(2)), 201);
    OpenApiSchemas.assertValid("TestPlan", plan);
    return plan;
  }

  static JsonNode plan(Actor by, JsonNode plan) {
    JsonNode body =
        ok(by.browser().get("/api/v1/test-plans/" + plan.path("testPlanId").asString()));
    OpenApiSchemas.assertValid("TestPlan", body);
    return body;
  }

  static HttpResponse<String> update(Actor by, JsonNode plan, String json) {
    return by.browser()
        .put(
            "/api/v1/test-plans/" + plan.path("testPlanId").asString(),
            json,
            Map.of("If-Match", plan.path("etag").asString()));
  }

  static HttpResponse<String> startProof(Actor by, JsonNode plan, String target, String method) {
    return by.browser()
        .post(
            "/api/v1/test-plans/" + plan.path("testPlanId").asString() + "/ownership-proofs",
            Passkey.json().writeValueAsString(Map.of("target", target, "method", method)));
  }

  static HttpResponse<String> verify(Actor by, JsonNode proof) {
    return by.browser()
        .post(
            "/api/v1/ownership-proofs/"
                + proof.path("ownershipProofId").asString()
                + "/verification",
            "{}");
  }

  static String file(JsonNode proof) {
    return "/.well-known/psc-challenge/" + proof.path("ownershipProofId").asString();
  }

  void prove(JsonNode plan) {
    JsonNode proof = status(startProof(world.manager, plan, TARGET, "http_file"), 201);
    OpenApiSchemas.assertValid("OwnershipProof", proof);
    assertThat(proof.path("location").asString()).isEqualTo(TARGET + file(proof));
    PRACTICE_SITE.put(file(proof), page(200, proof.path("challenge").asString() + "\n"));
    JsonNode done = ok(verify(world.manager, proof));
    OpenApiSchemas.assertValid("OwnershipProof", done);
    assertThat(done.path("status").asString()).isEqualTo("verified");
  }

  String membership(Actor of) {
    return Fixtures.text(
        "SELECT id::text FROM psc.membership WHERE tenant_id = ? AND user_id = ?",
        world.tenant.id(),
        of.userId());
  }

  HttpResponse<String> name(Actor by, Actor who, String decision) {
    String body = "{\"decision\":\"" + decision + "\"}";
    String id = membership(who);
    return by.browser()
        .post(
            "/api/v1/memberships/" + id + "/testing-signatory",
            body,
            Map.of(
                "X-Step-Up-Assertion",
                by.key()
                    .approve(by.browser(), "designateTestingSignatory", "membership", id, body)));
  }

  void named(Actor who) {
    JsonNode first = ok(name(world.admin, who, "approve"));
    OpenApiSchemas.assertValid("TestingSignatory", first);
    assertThat(first.path("state").asString()).isEqualTo("proposed");
    assertThat(ok(name(admin2, who, "approve")).path("state").asString()).isEqualTo("confirmed");
  }

  UUID document(Actor by) {
    UUID upload = EvidenceFlow.upload(by, assessment, "SDS-1.1");
    EvidenceFlow.accept(intake, world.tenant.id(), upload);
    return upload;
  }

  static String signature(JsonNode plan, UUID document, String until) {
    return Passkey.json()
        .writeValueAsString(
            body(
                "planDigest",
                plan.path("planDigest").asString(),
                "signedDocumentUploadId",
                document.toString(),
                "validUntil",
                until));
  }

  static HttpResponse<String> sign(Actor by, JsonNode plan, String body) {
    String id = plan.path("testPlanId").asString();
    String etag = plan.path("etag").asString();
    return by.browser()
        .post(
            "/api/v1/test-plans/" + id + "/authorizations",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(),
                        "signTestAuthorization",
                        "test_plan",
                        id,
                        bound(etag, body))));
  }

  /** Signed by the security manager; returns the review. */
  String signed(JsonNode plan) {
    JsonNode signed =
        status(sign(security, plan, signature(plan, document(security), in(30))), 201);
    return signed.path("reviewId").asString();
  }

  JsonNode approved() {
    named(security);
    JsonNode plan = created();
    prove(plan);
    ok(decide(world.manager2, signed(plan), "approve"));
    return plan(world.manager, plan);
  }

  static HttpResponse<String> revoke(Actor by, JsonNode plan) {
    return by.browser()
        .post(
            "/api/v1/test-authorizations/"
                + plan.path("authorization").path("authorizationId").asString()
                + "/revocation",
            "{}");
  }

  JsonNode test(Actor by, String testId) {
    JsonNode all = ok(by.browser().get("/api/v1/assessments/" + assessment + "/required-tests"));
    OpenApiSchemas.assertValid("RequiredTests", all);
    return all.path("items")
        .valueStream()
        .filter(t -> t.path("testId").asString().equals(testId))
        .findFirst()
        .orElseThrow();
  }

  HttpResponse<String> block(Actor by, String testId, String json) {
    return by.browser()
        .put("/api/v1/assessments/" + assessment + "/required-tests/" + testId + "/block", json);
  }

  static final String BLOCK =
      "{\"blocked\":true,\"reasonCode\":\"no_access\",\"reason\":\"The site is not reachable\"}";

  String testing(String requirement) {
    return requirement(world.manager, assessment, requirement).path("testing").asString();
  }

  static String code(HttpResponse<String> response, int status) {
    return status(response, status).path("code").asString();
  }

  static List<String> problems(HttpResponse<String> response) {
    return status(response, 422)
        .path("violations")
        .valueStream()
        .map(v -> v.path("code").asString())
        .toList();
  }

  static void withoutTriggers(String table, String sql, Object... values) {
    Fixtures.exec("ALTER TABLE psc." + table + " DISABLE TRIGGER USER");
    try {
      Fixtures.exec(sql, values);
    } finally {
      Fixtures.exec("ALTER TABLE psc." + table + " ENABLE TRIGGER USER");
    }
  }

  static String state(JsonNode plan) {
    return Fixtures.text(
        "SELECT status FROM psc.security_test_authorization WHERE id = ?::uuid",
        plan.path("authorization").path("authorizationId").asString());
  }

  /** What the database says to a direct write of this person, or null if it accepts it. */
  String refusal(Actor as, String sql) throws SQLException {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        s.execute("SELECT set_config('app.user_id', '" + as.userId() + "', true)");
        s.execute(sql);
        return null;
      } catch (SQLException e) {
        return e.getMessage();
      } finally {
        c.rollback();
      }
    }
  }
}
