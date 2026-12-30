package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.bound;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.task;
import static com.psc.core.support.AssessmentWorld.transition;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Planning security tests and permitting them with two people (M7, ADR-0022). */
class SecurityTestPlanTest extends PipelineHttpTest {

  static final String TARGET = "https://practice.psc.test:8443";

  @Autowired EvidenceIntake intake;
  @TempDir Path artifacts;

  AssessmentWorld world;
  Actor admin2;
  Actor security;
  String assessment;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1", PackFixtures::testable);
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

  // ---------- The way through ----------

  @Test
  void aTestNeedsAPlanControlOverTheTargetASignatureAndAThirdPerson() {
    JsonNode tls = test(world.assessor, "SDS-T-TLS");
    assertThat(tls.path("state").asString()).isEqualTo("planned");
    assertThat(tls.path("tool").asString()).isEqualTo("psc-web-check");
    // The attacking profile is not even shown, and the attacking test cannot be done.
    assertThat(tls.path("profiles").toString()).contains("tls-default").doesNotContain("tls-hard");
    assertThat(test(world.assessor, "SDS-T-ATTACK").path("state").asString()).isEqualTo("blocked");

    JsonNode plan = created();
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
    assertThat(testing("SDS-1.2")).isEqualTo("blocked");
    assertThat(plan.path("signRefusal").asString()).isEqualTo("author");
    assertThat(plan(security, plan).path("signRefusal").asString()).isEqualTo("not_signatory");
    UUID document = document(security);
    String signature = signature(plan, document, in(30));
    assertThat(code(sign(security, plan, signature), 403)).isEqualTo("NOT_TESTING_SIGNATORY");

    // One administrator is not enough.
    ok(name(world.admin, security, "approve"));
    assertThat(code(sign(security, plan, signature), 403)).isEqualTo("NOT_TESTING_SIGNATORY");
    ok(name(admin2, security, "approve"));
    assertThat(plan(security, plan).path("signRefusal").asString()).isEqualTo("proof_missing");
    assertThat(code(sign(security, plan, signature), 409)).isEqualTo("TEST_PLAN_PROOF_MISSING");
    prove(plan);
    assertThat(plan(security, plan).path("maySign").asBoolean()).isTrue();

    // Without the passkey, for another plan text, or with a document of somebody else: no.
    HttpResponse<String> bare =
        security
            .browser()
            .post(
                "/api/v1/test-plans/" + plan.path("testPlanId").asString() + "/authorizations",
                signature,
                Map.of("If-Match", plan.path("etag").asString()));
    assertThat(code(bare, 403)).isEqualTo("STEP_UP_REQUIRED");
    String otherDigest =
        signature.replace(plan.path("planDigest").asString(), EvidenceFlow.sha256("other"));
    assertThat(code(sign(security, plan, otherDigest), 409)).isEqualTo("TEST_PLAN_CHANGED");
    assertThat(code(sign(security, plan, signature(plan, document(world.manager), in(30))), 409))
        .isEqualTo("DOCUMENT_NOT_ACCEPTED");
    UUID unchecked = EvidenceFlow.upload(security, assessment, "SDS-1.1");
    assertThat(code(sign(security, plan, signature(plan, unchecked, in(30))), 409))
        .isEqualTo("DOCUMENT_NOT_ACCEPTED");
    assertThat(code(sign(security, plan, signature(plan, document, in(2))), 400))
        .isEqualTo("VALIDITY_NOT_ALLOWED");
    assertThat(code(sign(security, plan, signature(plan, document, in(91))), 400))
        .isEqualTo("VALIDITY_NOT_ALLOWED");

    JsonNode signed = status(sign(security, plan, signature), 201);
    String review = signed.path("reviewId").asString();
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
    // Neither the author nor the signatory approves.
    assertThat(code(decide(world.manager, review, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    assertThat(code(decide(security, review, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    assertThat(task(world.manager2, review)).isNotNull();
    JsonNode task = ok(world.manager2.browser().get("/api/v1/reviews/" + review));
    assertThat(task.toString()).contains(plan.path("planDigest").asString(), TARGET, "tls-default");
    ok(decide(world.manager2, review, "approve"));
    assertThat(testing("SDS-1.1")).isEqualTo("authorized");
    JsonNode done = plan(world.assessor, plan);
    assertThat(done.path("status").asString()).isEqualTo("authorized");
    assertThat(done.path("authorization").path("state").asString()).isEqualTo("approved");

    // Stopping needs no passkey; whoever only reads cannot.
    Actor auditor = world.actor("readonly_auditor");
    assertThat(revoke(auditor, done).statusCode()).isEqualTo(403);
    JsonNode stopped = ok(revoke(world.owner, done));
    OpenApiSchemas.assertValid("TestingStopped", stopped);
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
    assertThat(code(revoke(world.owner, done), 409)).isEqualTo("AUTHORIZATION_ENDED");
  }

  @Test
  void everyChangeOfThePlanEndsSignatureAndApproval() {
    JsonNode plan = approved();
    assertThat(code(update(world.manager, plan, sameAs(plan)), 409)).isEqualTo("NO_CHANGE");
    JsonNode changed = ok(update(world.manager2, plan, planBody(3)));
    assertThat(changed.path("status").asString()).isEqualTo("awaiting_authorization");
    assertThat(changed.path("authorization").path("state").asString()).isEqualTo("superseded");
    assertThat(changed.path("planDigest").asString())
        .isNotEqualTo(plan.path("planDigest").asString());
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
    assertThat(update(world.manager, plan, planBody(4)).statusCode()).isEqualTo(412);

    // A waiting approval goes away with the change.
    String review = signed(changed);
    assertThat(task(world.admin, review)).isNotNull();
    // Whoever wrote an earlier revision stays an author.
    assertThat(code(decide(world.manager, review, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    ok(update(world.manager, changed, planBody(4)));
    assertThat(task(world.admin, review)).isNull();
    assertThat(decide(world.admin, review, "approve").statusCode()).isIn(404, 409, 412);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.security_test_authorization WHERE tenant_id = ?"
                    + " AND ended_at IS NULL",
                world.tenant.id()))
        .isZero();
  }

  private static String sameAs(JsonNode plan) {
    return Passkey.json()
        .writeValueAsString(
            body(
                "tests",
                List.of(Map.of("testId", "SDS-T-TLS", "profileId", "tls-default")),
                "targets",
                List.of(TARGET),
                "window",
                plan.path("window"),
                "limits",
                plan.path("limits")));
  }

  @Test
  void whatChangedSinceTheSignatureStopsTheApproval() {
    named(security);
    JsonNode plan = created();
    prove(plan);
    String review = signed(plan);
    withoutTriggers(
        "target_ownership_proof",
        "UPDATE psc.target_ownership_proof SET verified_at = now() - interval '91 days',"
            + " expires_at = now() - interval '1 day' WHERE tenant_id = ?",
        world.tenant.id());
    assertThat(code(decide(world.manager2, review, "approve"), 409))
        .isEqualTo("TEST_PLAN_PROOF_MISSING");
    prove(plan);
    ok(name(world.admin, security, "reject"));
    assertThat(code(decide(world.manager2, review, "approve"), 409))
        .isEqualTo("NOT_TESTING_SIGNATORY");
    ok(decide(world.manager2, review, "reject"));
    assertThat(plan(world.manager, plan).path("authorization").path("state").asString())
        .isEqualTo("rejected");
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
  }

  @Test
  void onlyHarmlessTestsAgainstThePracticeWebsiteArePossible() {
    assertThat(problems(create(world.manager, planBody("SDS-T-TLS", "tls-hard", TARGET, 2, -1, 7))))
        .containsExactly("PROFILE_NOT_ALLOWED");
    assertThat(
            problems(
                create(world.manager, planBody("SDS-T-ATTACK", "tls-default", TARGET, 2, -1, 7))))
        .containsExactly("TEST_BLOCKED");
    assertThat(
            problems(create(world.manager, planBody("SDS-T-NEW", "tls-default", TARGET, 2, -1, 7))))
        .containsExactly("TEST_NOT_NEEDED");
    for (String other :
        List.of(
            "https://example.com",
            "https://practice.psc.test",
            "https://practice.psc.test:8443/admin",
            "https://practice.psc.test:8443@example.com",
            "https://PRACTICE.psc.test:8443",
            "http://127.0.0.1:5432",
            "https://169.254.169.254")) {
      assertThat(
              problems(
                  create(world.manager, planBody("SDS-T-TLS", "tls-default", other, 2, -1, 7))))
          .as(other)
          .containsExactly("TARGET_NOT_ALLOWED");
    }
    assertThat(problems(create(world.manager, planBody(6)))).containsExactly("TOO_FAST");
    int[][] windows = {{-9, -1}, {1, 16}, {85, 91}, {3, 2}};
    for (int[] w : windows) {
      assertThat(
              problems(
                  create(
                      world.manager, planBody("SDS-T-TLS", "tls-default", TARGET, 2, w[0], w[1]))))
          .containsExactly("WINDOW_NOT_ALLOWED");
    }
    assertThat(create(world.manager, planBody(21)).statusCode()).isEqualTo(400);
    JsonNode plan = created();
    assertThat(code(create(world.manager, planBody(2)), 409)).isEqualTo("TEST_PLAN_EXISTS");
    assertThat(code(startProof(world.manager, plan, "https://example.com", "http_file"), 400))
        .isEqualTo("TARGET_NOT_ALLOWED");
    assertThat(code(startProof(world.manager, plan, TARGET, "dns_txt"), 400))
        .isEqualTo("METHOD_NOT_AVAILABLE");
  }

  @Test
  void onlyTheExactFileOnTheWebsiteProvesControl() {
    JsonNode plan = created();
    JsonNode proof = status(startProof(world.manager, plan, TARGET, "http_file"), 201);
    String challenge = proof.path("challenge").asString();
    String elsewhere = "/elsewhere/" + UUID.randomUUID();
    PRACTICE_SITE.put(elsewhere, page(200, challenge));
    com.sun.net.httpserver.HttpHandler redirect =
        exchange -> {
          exchange.getResponseHeaders().add("Location", elsewhere);
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        };
    com.sun.net.httpserver.HttpHandler slow =
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().write(challenge.getBytes());
          exchange.getResponseBody().flush();
          try {
            Thread.sleep(10_000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          exchange.close();
        };
    var wrong =
        List.of(
            page(404, challenge),
            page(201, challenge),
            page(200, "x" + challenge),
            page(200, challenge + " and more"),
            page(200, challenge + " ".repeat(100_000)),
            redirect,
            slow);
    assertThat(ok(verify(world.manager, proof)).path("status").asString()).isEqualTo("failed");
    for (var handler : wrong) {
      PRACTICE_SITE.put(file(proof), handler);
      long begun = System.nanoTime();
      assertThat(ok(verify(world.manager, proof)).path("status").asString()).isEqualTo("failed");
      assertThat(System.nanoTime() - begun).isLessThan(8_000_000_000L);
    }
    PRACTICE_SITE.put(file(proof), page(200, challenge));
    assertThat(ok(verify(world.manager, proof)).path("status").asString()).isEqualTo("verified");
    assertThat(code(verify(world.manager, proof), 409)).isEqualTo("PROOF_OVER");
  }

  // ---------- Blocked tests ----------

  @Test
  void aBlockedTestNeverCountsAsDone() {
    JsonNode plan = approved();
    // No reason, and words that claim a certificate.
    assertThat(code(block(world.manager, "SDS-T-TLS", "{\"blocked\":true}"), 400))
        .isEqualTo("INVALID_REQUEST");
    assertThat(
            block(world.manager, "SDS-T-TLS", BLOCK.replace("The site", "We are certified, it"))
                .statusCode())
        .isEqualTo(422);
    JsonNode blocked = ok(block(world.manager, "SDS-T-TLS", BLOCK));
    OpenApiSchemas.assertValid("RequiredTest", blocked);
    assertThat(blocked.path("state").asString()).isEqualTo("blocked");
    assertThat(testing("SDS-1.1")).isEqualTo("blocked");
    // The permission covered this test, so it ends.
    assertThat(plan(world.manager, plan).path("authorization").path("state").asString())
        .isEqualTo("revoked");
    assertThat(
            problems(propose(world.assessor, assessment, "SDS-1.1", "finding", "satisfied", "ok")))
        .contains("GUARDRAIL_G14_BLOCKED_TEST");
    assertThat(code(block(world.manager, "SDS-T-TLS", BLOCK), 409)).isEqualTo("NO_CHANGE");
    ok(block(world.manager, "SDS-T-TLS", "{\"blocked\":false}"));
    assertThat(testing("SDS-1.1")).isEqualTo("awaiting_authorization");
    // What the platform cannot do is not lifted by a person.
    assertThat(code(block(world.manager, "SDS-T-ATTACK", "{\"blocked\":false}"), 409))
        .isEqualTo("NO_CHANGE");
    assertThat(block(world.manager, "SDS-T-NONE", BLOCK).statusCode()).isEqualTo(404);
  }

  @Test
  void theLifecycleLeavesOutNoTest() {
    String why = "The component handles marketing content only and is outside the boundary.";
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            assessment);
    ok(decide(world.owner, profile, "approve"));
    move(world.manager, assessment, "scoping");
    JsonNode out =
        AssessmentWorld.created(
            AssessmentWorld.scope(world.manager, assessment, "marketing-site", "out", why));
    move(world.manager, assessment, "scope_review");
    ok(decide(world.assessor, out.path("reviewId").asString(), "approve"));
    move(world.manager, assessment, "applicability");
    ok(propose(world.manager, assessment, "SDS-1.1", "applicability", "applicable", why));
    JsonNode na =
        ok(propose(world.manager, assessment, "SDS-1.2", "applicability", "not_applicable", why));
    ok(decide(world.assessor, na.path("reviewId").asString(), "approve"));
    move(world.manager, assessment, "planning");
    assertThat(testing("SDS-1.1")).isEqualTo("planned");
    assertThat(testing("SDS-1.2")).isEqualTo("not_required");
    move(world.manager, assessment, "collection");
    assertThat(problems(transition(world.manager, assessment, "validation")))
        .contains("LIFECYCLE_TESTS_AWAITING_AUTHORIZATION");
    move(world.manager, assessment, "testing_authorization");
    assertThat(problems(transition(world.manager, assessment, "pending_test_results")))
        .contains("LIFECYCLE_TESTS_AWAITING_AUTHORIZATION");
    JsonNode plan = approved();
    // Permitted is not done, for the result either.
    assertThat(
            problems(propose(world.assessor, assessment, "SDS-1.1", "finding", "satisfied", "ok")))
        .contains("GUARDRAIL_G14_TEST_NOT_DONE");
    move(world.manager, assessment, "pending_test_results");
    assertThat(problems(transition(world.manager, assessment, "validation")))
        .contains("LIFECYCLE_TESTS_IN_PROGRESS");
    // A permission that ends leaves the test undone; it does not open the way.
    ok(revoke(security, plan));
    assertThat(problems(transition(world.manager, assessment, "validation")))
        .contains("LIFECYCLE_TESTS_AWAITING_AUTHORIZATION");
    ok(block(world.manager, "SDS-T-TLS", BLOCK));
    move(world.manager, assessment, "validation");
  }

  // ---------- People ----------

  @Test
  void twoAdministratorsNameTheSignatoryAndNobodyThemself() {
    assertThat(code(name(world.admin, world.admin, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    assertThat(code(name(world.admin, world.manager, "approve"), 409))
        .isEqualTo("SIGNATORY_NOT_ELIGIBLE");
    String body = "{\"decision\":\"approve\"}";
    HttpResponse<String> bare =
        world
            .admin
            .browser()
            .post("/api/v1/memberships/" + membership(security) + "/testing-signatory", body);
    assertThat(code(bare, 403)).isEqualTo("STEP_UP_REQUIRED");
    HttpResponse<String> manager =
        security
            .browser()
            .post("/api/v1/memberships/" + membership(admin2) + "/testing-signatory", body);
    assertThat(code(manager, 403)).isEqualTo("FORBIDDEN");
    ok(name(world.admin, security, "approve"));
    assertThat(code(name(world.admin, security, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    // The proposal of somebody who is no administrator any more does not count.
    Fixtures.exec(
        "UPDATE psc.membership SET roles = '{readonly_auditor}' WHERE id = ?::uuid",
        membership(world.admin));
    assertThat(ok(name(admin2, security, "approve")).path("state").asString())
        .isEqualTo("proposed");
    Fixtures.exec(
        "UPDATE psc.membership SET roles = '{org_admin}' WHERE id = ?::uuid",
        membership(world.admin));
    ok(name(admin2, security, "reject"));
    ok(name(world.admin, security, "approve"));
    // An administrator proposed by another cannot confirm themself.
    ok(name(world.admin, admin2, "approve"));
    assertThat(code(name(admin2, admin2, "approve"), 403)).isEqualTo("SOD_VIOLATION");
    ok(name(admin2, security, "approve"));
    JsonNode members = ok(admin2.browser().get("/api/v1/memberships"));
    assertThat(members.toString()).contains("\"testingSignatory\":\"confirmed\"");
    assertThat(code(name(admin2, security, "approve"), 409)).isEqualTo("SIGNATORY_CHANGED");
    ok(name(admin2, security, "reject"));
    assertThat(code(name(admin2, security, "reject"), 409)).isEqualTo("SIGNATORY_CHANGED");
  }

  @Test
  void aSignatoryWhoseAccessWasRenewedIsNamedAgain() {
    named(security);
    JsonNode plan = created();
    prove(plan);
    assertThat(plan(security, plan).path("maySign").asBoolean()).isTrue();
    Fixtures.exec(
        "UPDATE psc.membership SET valid_from = now() WHERE id = ?::uuid", membership(security));
    assertThat(plan(security, plan).path("signRefusal").asString()).isEqualTo("not_signatory");
    named(security);
    assertThat(plan(security, plan).path("maySign").asBoolean()).isTrue();
  }

  @Test
  void rolesOtherProductsAndOtherCompaniesAreKeptApart() throws Exception {
    JsonNode plan = approved();
    String id = plan.path("testPlanId").asString();
    for (Actor reader : List.of(world.owner, world.assessor, world.admin)) {
      assertThat(create(reader, planBody(2)).statusCode()).isEqualTo(403);
      assertThat(update(reader, plan, planBody(3)).statusCode()).isEqualTo(403);
      assertThat(block(reader, "SDS-T-TLS", BLOCK).statusCode()).isEqualTo(403);
      assertThat(startProof(reader, plan, TARGET, "http_file").statusCode()).isEqualTo(403);
    }
    assertThat(stop(world.owner).statusCode()).isEqualTo(403);
    assertThat(stop(world.assessor).statusCode()).isEqualTo(403);

    AssessmentWorld other =
        new AssessmentWorld(port, artifacts.resolve("other"), "sds-1", PackFixtures::testable);
    Actor scoped = world.actor("security_manager");
    Fixtures.scopeToProducts(scoped.userId(), UUID.randomUUID().toString());
    Actor foreign = other.actor("security_manager");
    for (Actor by : List.of(scoped, foreign)) {
      String base = "/api/v1/assessments/" + assessment;
      assertThat(by.browser().get(base + "/required-tests").statusCode()).isEqualTo(404);
      assertThat(by.browser().get(base + "/test-plans").statusCode()).isEqualTo(404);
      assertThat(create(by, planBody(2)).statusCode()).isEqualTo(404);
      assertThat(block(by, "SDS-T-TLS", BLOCK).statusCode()).isEqualTo(404);
      assertThat(by.browser().get("/api/v1/test-plans/" + id).statusCode()).isEqualTo(404);
      assertThat(update(by, plan, planBody(3)).statusCode()).isEqualTo(404);
      assertThat(startProof(by, plan, TARGET, "http_file").statusCode()).isEqualTo(404);
      JsonNode proof = plan.path("targets").get(0).path("proof");
      assertThat(verify(by, proof).statusCode()).isEqualTo(404);
      assertThat(sign(by, plan, signature(plan, UUID.randomUUID(), in(30))).statusCode())
          .isEqualTo(404);
      assertThat(revoke(by, plan).statusCode()).isEqualTo(404);
    }
    assertThat(name(other.admin, security, "approve").statusCode()).isEqualTo(404);
    // Stopping everything reaches the own company only.
    assertThat(ok(stop(foreign)).path("ended").asInt()).isZero();
    assertThat(plan(world.manager, plan).path("status").asString()).isEqualTo("authorized");
    Fixtures.revokeAll(security.userId());
    assertThat(security.browser().get("/api/v1/test-plans/" + id).statusCode()).isIn(401, 403);
  }

  static HttpResponse<String> stop(Actor by) {
    return by.browser().post("/api/v1/testing/emergency-stop", "{\"reason\":\"Something is off\"}");
  }

  @Test
  void theEmergencyStopEndsEveryPermissionEvenWhenThePackNoLongerVerifies() {
    JsonNode plan = approved();
    // A changed bundle hash: the content of the pack is not used any more.
    withoutTriggers(
        "pack_version",
        "UPDATE psc.pack_version SET bundle_sha256 ="
            + " encode(sha256(convert_to(pack_id, 'UTF8')), 'hex') WHERE pack_id = ?",
        world.packId);
    assertThat(
            code(
                security.browser().get("/api/v1/assessments/" + assessment + "/required-tests"),
                409))
        .isEqualTo("PACK_INTEGRITY_FAILED");
    JsonNode stopped = ok(stop(security));
    OpenApiSchemas.assertValid("TestingStopped", stopped);
    assertThat(stopped.path("ended").asInt()).isEqualTo(1);
    assertThat(
            Fixtures.text(
                "SELECT status FROM psc.security_test_authorization WHERE id = ?::uuid",
                plan.path("authorization").path("authorizationId").asString()))
        .isEqualTo("revoked");
    assertThat(ok(stop(world.admin)).path("ended").asInt()).isZero();
  }

  @Test
  void aPermittedTestCannotBeSkippedFromCollecting() {
    JsonNode plan = approved();
    withoutTriggers(
        "assessment_version",
        "UPDATE psc.assessment_version SET lifecycle_state = 'collection' WHERE assessment_id ="
            + " ?::uuid",
        assessment);
    assertThat(problems(transition(world.manager, assessment, "validation")))
        .contains("LIFECYCLE_TESTS_IN_PROGRESS")
        .doesNotContain("LIFECYCLE_TESTS_AWAITING_AUTHORIZATION");
    assertThat(state(plan)).isEqualTo("approved");
  }

  @Test
  void aStopWorksWithoutThePackAndWithoutTheRightToIt() {
    JsonNode plan = approved();
    Fixtures.exec("DELETE FROM psc.pack_entitlement WHERE pack_id = ?", world.packId);
    ok(revoke(security, plan));
    assertThat(state(plan)).isEqualTo("revoked");
  }

  @Test
  void oneHeldPermissionDoesNotKeepTheOthersAlive() throws Exception {
    JsonNode held = approved();
    String first = assessment;
    assessment = world.createAssessment(world.manager);
    JsonNode free = created();
    prove(free);
    ok(decide(world.manager2, signed(free), "approve"));
    free = plan(world.manager, free);
    assertThat(assessment).isNotEqualTo(first);
    try (Connection c = Fixtures.asOwner()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        s.execute(
            "SELECT 1 FROM psc.security_test_plan WHERE id = '"
                + held.path("testPlanId").asString()
                + "' FOR UPDATE");
      }
      JsonNode stopped = ok(stop(security));
      assertThat(stopped.path("ended").asInt()).isEqualTo(1);
      assertThat(stopped.path("left").asInt()).isEqualTo(1);
      assertThat(state(free)).isEqualTo("revoked");
      assertThat(state(held)).isEqualTo("approved");
      c.rollback();
    }
    // No body, or one that is no JSON, stops it too.
    assertThat(
            ok(security.browser().post("/api/v1/testing/emergency-stop", "not json"))
                .path("ended")
                .asInt())
        .isEqualTo(1);
    assertThat(state(held)).isEqualTo("revoked");
  }

  @Test
  void aPermissionEndsWithItsAssessment() {
    JsonNode plan = approved();
    move(world.manager, assessment, "cancelled");
    assertThat(state(plan)).isEqualTo("revoked");
  }

  private void inFinalReview(String testing) {
    withoutTriggers(
        "requirement_status",
        "UPDATE psc.requirement_status SET applicability = 'applicable', finding ="
            + " 'insufficient_evidence', testing = CASE WHEN requirement_id = 'SDS-1.1' THEN ?"
            + " ELSE testing END WHERE tenant_id = ?",
        testing,
        world.tenant.id());
    withoutTriggers(
        "assessment_version",
        "UPDATE psc.assessment_version SET lifecycle_state = 'final_review' WHERE assessment_id ="
            + " ?::uuid",
        assessment);
  }

  @Test
  void completingLooksAtTheTestsAgainAndEndsThePermission() {
    JsonNode plan = approved();
    String unread = "{\"despiteUnreadEvidence\":true}";
    inFinalReview("not_required");
    assertThat(code(AssessmentWorld.complete(world.manager, assessment, unread), 409))
        .isEqualTo("TESTS_CHANGED");
    assertThat(state(plan)).isEqualTo("approved");
    inFinalReview("authorized");
    ok(AssessmentWorld.complete(world.manager, assessment, unread));
    assertThat(state(plan)).isEqualTo("revoked");
  }

  @Test
  void aNewVersionOfTheAssessmentTakesNoPermissionAlong() {
    JsonNode plan = approved();
    status(
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + assessment + "/versions", "{\"reason\":\"Again\"}"),
        202);
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'migration_approval' AND status = 'open'",
            assessment);
    ok(decide(world.manager2, review, "approve"));
    assertThat(state(plan)).isEqualTo("revoked");
    assertThat(
            ok(world.manager.browser().get("/api/v1/assessments/" + assessment + "/test-plans"))
                .size())
        .isZero();
  }

  @Test
  void aReplacedDocumentIsNotApproved() {
    named(security);
    JsonNode plan = created();
    prove(plan);
    UUID document = document(security);
    String review =
        status(sign(security, plan, signature(plan, document, in(30))), 201)
            .path("reviewId")
            .asString();
    withoutTriggers(
        "evidence_record",
        "UPDATE psc.evidence_record SET current_version_no = current_version_no + 1 WHERE id ="
            + " (SELECT evidence_id FROM psc.evidence_version WHERE upload_id = ?)",
        document);
    assertThat(ok(world.manager2.browser().get("/api/v1/reviews/" + review)).toString())
        .contains("document_since");
    assertThat(code(decide(world.manager2, review, "approve"), 409))
        .isEqualTo("DOCUMENT_NOT_ACCEPTED");
  }

  @Test
  void twoAccountsOfOnePersonAreOnePerson() {
    named(security);
    JsonNode plan = created();
    prove(plan);
    String email =
        Fixtures.text("SELECT email FROM psc.app_user WHERE id = ?", world.manager.userId());
    Fixtures.exec(
        "UPDATE psc.app_user SET email = upper(?) WHERE id = ?", email, security.userId());
    assertThat(plan(security, plan).path("signRefusal").asString()).isEqualTo("author");
    assertThat(code(sign(security, plan, signature(plan, document(security), in(30))), 403))
        .isEqualTo("SOD_VIOLATION");
    Fixtures.exec(
        "UPDATE psc.app_user SET email = 'someone@else.example' WHERE id = ?", security.userId());
    String review = signed(plan);
    Fixtures.exec("UPDATE psc.app_user SET email = ? WHERE id = ?", email, world.manager2.userId());
    assertThat(code(decide(world.manager2, review, "approve"), 403)).isEqualTo("SOD_VIOLATION");
  }

  // ---------- The database on its own ----------

  private String refusal(Actor as, String sql) throws SQLException {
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

  private String revision(JsonNode plan, Actor author, String tool, boolean intrusive) {
    return revision(plan, author, tool, intrusive, tool);
  }

  /** {@code said} is the tool in the text that is signed. */
  private String revision(
      JsonNode plan, Actor author, String tool, boolean intrusive, String said) {
    String text =
        "json_build_object('planId', '"
            + plan.path("testPlanId").asString()
            + "', 'revision', 2, 'tests', json_build_array(json_build_object('tool', '"
            + said
            + "')), 'targets', json_build_array('"
            + TARGET
            + "'), 'window', json_build_object('notBefore', now(), 'notAfter', now()"
            + " + interval '1 day'))::text";
    return "INSERT INTO psc.security_test_plan_revision (tenant_id, plan_id, revision, content,"
        + " digest, tool_ids, intrusive, not_before, not_after, author_id) VALUES ('"
        + world.tenant.id()
        + "', '"
        + plan.path("testPlanId").asString()
        + "', 2, "
        + text
        + ", encode(sha256(convert_to("
        + text
        + ", 'UTF8')), 'hex'), ARRAY['"
        + tool
        + "'], "
        + intrusive
        + ", now(), now() + interval '1 day', '"
        + author.userId()
        + "')";
  }

  private String authorization(JsonNode plan, Actor signer, UUID document) {
    return "INSERT INTO psc.security_test_authorization (id, tenant_id, plan_id, revision,"
        + " plan_digest, document_upload_id, document_sha256, signed_by, valid_until) SELECT"
        + " gen_random_uuid(), '"
        + world.tenant.id()
        + "', '"
        + plan.path("testPlanId").asString()
        + "', 1, '"
        + plan.path("planDigest").asString()
        + "', u.id, u.received_sha256, '"
        + signer.userId()
        + "', now() + interval '30 days' FROM psc.evidence_upload u WHERE u.id = '"
        + document
        + "'";
  }

  @Test
  void theDatabaseItselfRefusesWhatThePermissionForbids() throws Exception {
    JsonNode plan = created();
    assertThat(refusal(world.manager, revision(plan, world.manager, "psc-web-check", false)))
        .isNull();
    assertThat(refusal(world.manager, revision(plan, world.manager, "psc-web-check", true)))
        .contains("check constraint");
    assertThat(refusal(world.manager, revision(plan, world.manager, "nmap", false)))
        .contains("psc:test_plan_invalid");
    assertThat(refusal(world.manager, revision(plan, world.manager, "psc-web-check", false, "zap")))
        .contains("psc:test_plan_invalid");
    assertThat(
            refusal(
                world.manager,
                "UPDATE psc.security_test_plan SET revision = 2;"
                    + " SET CONSTRAINTS ALL IMMEDIATE"))
        .contains("security_test_plan_latest");
    assertThat(refusal(world.manager, revision(plan, security, "psc-web-check", false)))
        .contains("psc:test_plan_invalid");

    // An author who is also a signatory; a person nobody named; a document of somebody else.
    UUID own = document(world.manager);
    UUID signers = document(security);
    assertThat(refusal(security, authorization(plan, security, signers)))
        .contains("psc:test_authorization_invalid");
    named(security);
    assertThat(refusal(security, authorization(plan, security, signers))).isNull();
    assertThat(refusal(security, authorization(plan, security, own)))
        .contains("psc:test_authorization_invalid");
    assertThat(refusal(world.manager, authorization(plan, security, signers)))
        .contains("psc:test_authorization_invalid");

    prove(plan);
    signed(plan);
    String approve =
        "UPDATE psc.security_test_authorization SET status = 'approved', approved_at = now(),"
            + " approved_by = '";
    assertThat(refusal(world.manager, approve + world.manager.userId() + "'"))
        .contains("psc:test_authorization_invalid");
    assertThat(refusal(security, approve + security.userId() + "'"))
        .contains("psc:test_authorization_invalid");
    assertThat(refusal(world.manager, approve + world.manager2.userId() + "'"))
        .contains("psc:test_authorization_invalid");
    // Somebody who may approve, but without the decided review.
    String third = approve + world.manager2.userId() + "'";
    assertThat(refusal(world.manager2, third)).contains("psc:test_authorization_invalid");
    String decided =
        "UPDATE psc.review_task SET status = 'decided', decision = 'approve', decided_at = now(),"
            + " decided_by = '"
            + world.manager2.userId()
            + "' WHERE kind = 'test_plan_approval'; ";
    assertThat(refusal(world.manager2, decided + third)).isNull();
    // A proof that held is not renewed, nor dated into the future.
    assertThat(
            refusal(
                world.manager,
                "UPDATE psc.target_ownership_proof SET checked_at = now(), verified_at = now(),"
                    + " expires_at = now() + interval '90 days'"))
        .contains("psc:ownership_proof_invalid");
    for (String table :
        List.of(
            "testing_signatory",
            "security_test_plan",
            "security_test_plan_revision",
            "security_test_authorization")) {
      assertThat(refusal(world.manager, "DELETE FROM psc." + table)).contains("permission denied");
    }
    assertThat(refusal(world.manager, "UPDATE psc.security_tool SET enabled = true"))
        .contains("permission denied");
  }
}
