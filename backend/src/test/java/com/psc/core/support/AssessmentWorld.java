package com.psc.core.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.packregistry.internal.PackOperator;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * A synthetic tenant with a product, an environment, an installed and entitled synthetic pack, and
 * signed-in actors with passkeys for step-up. Synthetic data only.
 */
public final class AssessmentWorld {

  /** A signed-in actor with an enrolled passkey. */
  public record Actor(Browser browser, Passkey key, UUID userId) {}

  public final int port;
  public final Tenant tenant;
  public final PackFixtures packs;
  public final PackOperator operator;
  public final String packId;
  public final PackContent pack;
  public final String productId;
  public final String environmentId;
  public final Actor admin;
  public final Actor manager;
  public final Actor manager2;
  public final Actor assessor;
  public final Actor assessor2;
  public final Actor owner;

  public AssessmentWorld(int port, Path artifacts, String basePack) throws Exception {
    this.port = port;
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    tenant = Fixtures.tenant("asm" + suffix);
    packs = new PackFixtures(artifacts);
    operator = packs.operator();
    operator.syncSources(
        PackFixtures.REPO.resolve("compliance-packs/source-register.json"),
        "email:ops.alice@ops.example.test");
    pack = PackFixtures.unique(basePack, suffix);
    packId = pack.packId();
    operator.install(
        packId, pack.packVersion(), packs.stage(pack), "email:ops.alice@ops.example.test");
    operator.entitle(tenant.id(), packId, "email:ops.alice@ops.example.test");
    admin = actor("org_admin");
    manager = actor("compliance_manager");
    manager2 = actor("compliance_manager");
    assessor = actor("internal_assessor");
    assessor2 = actor("internal_assessor");
    owner = actor("product_owner");
    String org =
        created(admin.browser().post("/api/v1/organizations", "{\"name\":\"Org\"}"))
            .path("organizationId")
            .asString();
    productId =
        created(
                admin
                    .browser()
                    .post("/api/v1/organizations/" + org + "/products", "{\"name\":\"P\"}"))
            .path("productId")
            .asString();
    environmentId =
        created(
                admin
                    .browser()
                    .post(
                        "/api/v1/products/" + productId + "/environments",
                        "{\"name\":\"Prod\",\"kind\":\"production\"}"))
            .path("environmentId")
            .asString();
  }

  public Actor actor(String... roles) {
    Users.SignedIn signedIn = Users.signIn(port, tenant, roles);
    Passkey key = new Passkey().enrol(signedIn.browser());
    return new Actor(signedIn.browser(), key, Fixtures.userId(tenant, signedIn.subject()));
  }

  public static JsonNode created(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isIn(200, 201);
    return Json.read(response.body());
  }

  public static JsonNode ok(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return Json.read(response.body());
  }

  /** Creates an assessment on the world's pack; returns its id. */
  public String createAssessment(Actor by) {
    HttpResponse<String> response =
        by.browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + environmentId
                    + "\",\"packIds\":[\""
                    + packId
                    + "\"],\"name\":\"Readiness\"}");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid("AssessmentSummary", body);
    return body.path("assessmentId").asString();
  }

  public static String etag(Actor by, String assessmentId) {
    HttpResponse<String> response = by.browser().get("/api/v1/assessments/" + assessmentId);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return response.headers().firstValue("ETag").orElseThrow();
  }

  public static HttpResponse<String> transition(Actor by, String assessmentId, String to) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/lifecycle-transitions",
            "{\"to\":\"" + to + "\"}",
            Map.of("If-Match", etag(by, assessmentId)));
  }

  public static void move(Actor by, String assessmentId, String... states) {
    for (String state : states) {
      HttpResponse<String> response = transition(by, assessmentId, state);
      assertThat(response.statusCode()).as(state + ": " + response.body()).isEqualTo(200);
    }
  }

  /** The requirement status item and its ETag. */
  public static JsonNode requirement(Actor by, String assessmentId, String requirementId) {
    for (JsonNode item :
        ok(by.browser().get("/api/v1/assessments/" + assessmentId + "/requirements"))
            .path("items")) {
      if (item.path("requirementId").asString().equals(requirementId)) {
        return item;
      }
    }
    throw new AssertionError("no requirement " + requirementId);
  }

  public static HttpResponse<String> propose(
      Actor by,
      String assessmentId,
      String requirementId,
      String dimension,
      String value,
      String rationale) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", dimension);
    body.put("proposedValue", value);
    body.put("rationale", rationale);
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/requirements/" + requirementId + "/proposals",
            Passkey.json().writeValueAsString(body),
            Map.of(
                "If-Match", requirement(by, assessmentId, requirementId).path("etag").asString()));
  }

  /** The caller's view of a review task (from their queue), or null if not in their queue. */
  public static JsonNode task(Actor by, String reviewId) {
    for (JsonNode item : ok(by.browser().get("/api/v1/reviews")).path("items")) {
      if (item.path("reviewId").asString().equals(reviewId)) {
        return item;
      }
    }
    return null;
  }

  /** The step-up body for operations with If-Match: {ifMatch, request} (ADR-0025 am. 1). */
  public static String bound(String ifMatch, String requestJson) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("ifMatch", ifMatch);
    body.put("request", Passkey.json().readTree(requestJson));
    return Passkey.json().writeValueAsString(body);
  }

  /** Decides a review with step-up; the task must be in the decider's queue. */
  public static HttpResponse<String> decide(Actor by, String reviewId, String decision) {
    JsonNode task = task(by, reviewId);
    String etag = task == null ? "\"rt-1\"" : task.path("etag").asString();
    String body = "{\"decision\":\"" + decision + "\",\"rationale\":\"Reviewed\"}";
    return by.browser()
        .post(
            "/api/v1/reviews/" + reviewId + "/decision",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(), "decideReview", "review_task", reviewId, bound(etag, body))));
  }

  public static HttpResponse<String> complete(Actor by, String assessmentId) {
    String etag = etag(by, assessmentId);
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/completion",
            "{}",
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(),
                        "requestCompletion",
                        "assessment",
                        assessmentId,
                        bound(etag, "{}"))));
  }

  public static HttpResponse<String> scope(
      Actor by, String assessmentId, String component, String decision, String justification) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("componentRef", component);
    body.put("category", "out".equals(decision) ? "out_of_scope_candidate" : "cde");
    body.put("decision", decision);
    body.put("justification", justification);
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/scope-decisions",
            Passkey.json().writeValueAsString(body));
  }
}
