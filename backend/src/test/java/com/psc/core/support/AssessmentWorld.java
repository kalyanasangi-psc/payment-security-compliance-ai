package com.psc.core.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.packregistry.internal.PackOperator;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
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

  /** The only component of the environment, until a test describes it in its own way. */
  public static final String COMPONENT = "payment-api";

  private boolean described;
  public final Actor manager2;
  public final Actor assessor;
  public final Actor assessor2;
  public final Actor owner;

  public AssessmentWorld(int port, Path artifacts, String basePack) throws Exception {
    this(
        port,
        artifacts,
        basePack,
        "sds-1".equals(basePack) ? PackFixtures::firstChapter : UnaryOperator.identity());
  }

  /** A world on a changed copy of the pack. */
  public AssessmentWorld(
      int port, Path artifacts, String basePack, UnaryOperator<PackContent> change)
      throws Exception {
    this.port = port;
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    tenant = Fixtures.tenant("asm" + suffix);
    packs = new PackFixtures(artifacts);
    operator = packs.operator();
    operator.syncSources(
        PackFixtures.REPO.resolve("compliance-packs/source-register.json"),
        "email:ops.alice@ops.example.test");
    pack = change.apply(PackFixtures.unique(basePack, suffix));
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

  /** Saves the next architecture version with these components and, if asked, confirms it. */
  public String architecture(boolean confirm, String... components) {
    String path = "/api/v1/environments/" + environmentId + "/architecture-versions";
    JsonNode versions = ok(manager.browser().get(path));
    List<Map<String, Object>> elements = new java.util.ArrayList<>();
    for (String name : components) {
      elements.add(
          Map.of("elementId", "c-" + (elements.size() + 1), "type", "application", "name", name));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    if (!versions.isEmpty()) {
      body.put("basedOn", versions.get(0).path("architectureVersionId").asString());
    }
    body.put("elements", elements);
    body.put("relationships", List.of());
    body.put("dataFlows", List.of());
    body.put("trustBoundaries", List.of());
    return saveArchitecture(body, confirm);
  }

  /** As above with this request. */
  public String saveArchitecture(Map<String, Object> body, boolean confirm) {
    String id =
        created(
                manager
                    .browser()
                    .post(
                        "/api/v1/environments/" + environmentId + "/architecture-versions",
                        Passkey.json().writeValueAsString(body)))
            .path("architectureVersionId")
            .asString();
    if (confirm) {
      ok(decideArchitecture(owner, id, "{\"decision\":\"confirm\"}"));
    }
    return id;
  }

  /** Decides about an architecture version in the state it has now. */
  public HttpResponse<String> decideArchitecture(Actor by, String id, String body) {
    String etag =
        ok(manager
                .browser()
                .get("/api/v1/environments/" + environmentId + "/architecture-versions"))
            .valueStream()
            .filter(v -> v.path("architectureVersionId").asString().equals(id))
            .map(v -> v.path("etag").asString())
            .findFirst()
            .orElse("\"av-0-open\"");
    return by.browser()
        .post(
            "/api/v1/architecture-versions/" + id + "/confirmation",
            body,
            Map.of("If-Match", etag));
  }

  /** Creates an assessment on the world's pack; returns its id. */
  public String createAssessment(Actor by) {
    if (!described) {
      described = true;
      architecture(true, COMPONENT);
    }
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

  /** Takes over the newest confirmed architecture, as after a change of it. */
  public void updateProfile(String assessmentId) {
    String path = "/api/v1/assessments/" + assessmentId + "/profile";
    String latest =
        ok(manager.browser().get(path))
            .path("latestArchitecture")
            .path("architectureVersionId")
            .asString();
    ok(manager.browser().post(path, "{\"architectureVersionId\":\"" + latest + "\"}"));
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
    return decide(by, reviewId, decision, "Reviewed");
  }

  /** As above with this reason; null sends none. */
  public static HttpResponse<String> decide(
      Actor by, String reviewId, String decision, String rationale) {
    JsonNode task = task(by, reviewId);
    String etag = task == null ? "\"rt-1\"" : task.path("etag").asString();
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("decision", decision);
    if (rationale != null) {
      request.put("rationale", rationale);
    }
    String body = Passkey.json().writeValueAsString(request);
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
    return complete(by, assessmentId, "{}");
  }

  public static HttpResponse<String> complete(Actor by, String assessmentId, String body) {
    String etag = etag(by, assessmentId);
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/completion",
            body,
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
                        bound(etag, body))));
  }

  /**
   * Drives an SDS-1 assessment along the path {@code AssessmentLifecycleTest} asserts step by step
   * to {@code approved_readiness}: profile confirmed, an approved scope exclusion, SDS-1.1
   * applicable with a downgraded finding, SDS-1.2 not applicable (approved) and accepted by a
   * second assessor. Returns the assessment id. Used by the gate 20 suite.
   */
  public String completeSds1() {
    String id = readySds1();
    HttpResponse<String> done = complete(manager, id);
    assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
    assertThat(Json.read(done.body()).path("lifecycleState").asString())
        .isEqualTo("approved_readiness");
    return id;
  }

  /** The path of {@link #completeSds1} up to the completion itself. */
  public String readySds1() {
    String justification =
        "The component handles marketing content only and is outside the documented boundary.";
    String id = createAssessment(manager);
    move(manager, id, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            id);
    assertThat(decide(owner, profile, "approve").statusCode()).isEqualTo(200);
    move(manager, id, "scoping");
    created(scope(manager, id, COMPONENT, "in", "It stores the demo data"));
    JsonNode exclusion = created(scope(manager, id, "marketing-site", "out", justification));
    move(manager, id, "scope_review");
    assertThat(decide(assessor, exclusion.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    move(manager, id, "applicability");
    ok(propose(manager, id, "SDS-1.1", "applicability", "applicable", "Component stores the data"));
    JsonNode na =
        ok(propose(manager, id, "SDS-1.2", "applicability", "not_applicable", justification));
    assertThat(decide(assessor, na.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    move(manager, id, "planning");
    askForEvidence(id, "SDS-EV-ENC"); // SDS-1.1, the only requirement that applies
    move(manager, id, "collection", "validation", "verification", "gap_analysis");
    move(manager, id, "reporting");
    created(report(manager, id, "compliance_gap_assessment"));
    move(manager, id, "final_review");
    ok(propose(assessor, id, "SDS-1.1", "finding", "satisfied", "Looks fine"));
    ok(propose(manager, id, "SDS-1.2", "finding", "not_applicable", justification));
    HttpResponse<String> accepted = accept(assessor2, id, "SDS-1.2");
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    return id;
  }

  /** The manager asks a colleague for the evidence of a definition of the pack. */
  public void askForEvidence(String assessmentId, String definitionId) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("definitionId", definitionId);
    body.put("ownerUserId", manager2.userId().toString());
    body.put("dueDate", LocalDate.now(ZoneOffset.UTC).plusDays(14).toString());
    created(
        manager
            .browser()
            .post(
                "/api/v1/assessments/" + assessmentId + "/evidence-requests",
                Passkey.json().writeValueAsString(body)));
  }

  /** Makes a report of the current version. */
  public static HttpResponse<String> report(Actor by, String assessmentId, String type) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/reports",
            "{\"reportType\":\"" + type + "\"}");
  }

  /** Accepts the conclusion of a requirement with the passkey. */
  public static HttpResponse<String> accept(Actor by, String assessmentId, String requirementId) {
    return acceptance(by, assessmentId, requirementId, "accept", null);
  }

  /** Accepts or rejects the conclusion of a requirement; a null comment is not sent. */
  public static HttpResponse<String> acceptance(
      Actor by, String assessmentId, String requirementId, String decision, String comment) {
    String etag = requirement(by, assessmentId, requirementId).path("etag").asString();
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("decision", decision);
    if (comment != null) {
      request.put("comment", comment);
    }
    String body = Passkey.json().writeValueAsString(request);
    return by.browser()
        .post(
            "/api/v1/assessments/"
                + assessmentId
                + "/requirements/"
                + requirementId
                + "/acceptance",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(),
                        "acceptRequirementConclusion",
                        "requirement_status",
                        assessmentId + ":" + requirementId,
                        bound(etag, body))));
  }

  /** A person says what is so; {@code component} is null for the environment. */
  public static HttpResponse<String> fact(
      Actor by, String assessmentId, String fact, String component, Object value) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/facts",
            "{\"fact\":\""
                + fact
                + "\","
                + (component == null ? "" : "\"component\":\"" + component + "\",")
                + "\"value\":"
                + value
                + "}");
  }

  /** The first category of the pinned pack for the decision, as a person would choose it. */
  public static String category(Actor by, String assessmentId, String decision) {
    HttpResponse<String> declared =
        by.browser().get("/api/v1/assessments/" + assessmentId + "/scope-categories");
    if (declared.statusCode() != 200) {
      return null; // a person without access: the decision itself is refused as well
    }
    return Json.read(declared.body())
        .valueStream()
        .filter(c -> decision.equals(c.path("decision").asString()))
        .map(c -> c.path("categoryId").asString())
        .findFirst()
        .orElse(null);
  }

  public static HttpResponse<String> scope(
      Actor by, String assessmentId, String component, String decision, String justification) {
    return scope(
        by, assessmentId, component, category(by, assessmentId, decision), decision, justification);
  }

  /**
   * Accepted evidence of an assessment as the pipeline leaves it, without running the pipeline; for
   * the last requirement, so that it stays out of the way.
   */
  public static String evidence(String assessmentId, UUID contributor) {
    UUID upload = UUID.randomUUID();
    UUID record = UUID.randomUUID();
    String hash = "'" + "a".repeat(64) + "'";
    String sql =
        """
        SET LOCAL session_replication_role = replica;
        INSERT INTO psc.evidence_upload (id, tenant_id, assessment_id, version_id, requirement_ids, uploaded_by,
            file_name, content_type, size_bytes, object_key, stage, received_at, received_sha256,
            received_size_bytes, scanned_at, scanner_version, parsed_at, parser_version, accepted_at,
            dlp_ruleset_version, evidence_id)
          SELECT '%1$s', v.tenant_id, v.assessment_id, v.id, ARRAY[r.requirement_id], '%3$s', 'network-plan.pdf',
              'application/pdf', 10, v.tenant_id || '/%1$s/k', 'accepted', now(), %4$s, 10, now(), '1', now(),
              '1', now(), '1.0.0', '%2$s'
            FROM psc.assessment_version v JOIN psc.assessment a ON a.id = v.assessment_id
              AND a.current_version_no = v.version_no
            JOIN LATERAL (SELECT requirement_id FROM psc.requirement_status s WHERE s.version_id = v.id
              ORDER BY ordinal DESC LIMIT 1) r ON true WHERE a.id = '%5$s';
        INSERT INTO psc.evidence_record (id, tenant_id, assessment_id, current_version_no)
          SELECT '%2$s', tenant_id, assessment_id, 1 FROM psc.evidence_upload WHERE id = '%1$s';
        INSERT INTO psc.evidence_version (id, tenant_id, evidence_id, version_no, upload_id, object_key,
            integrity_sha256, classification, trust_level, collection_method, collected_by, provenance)
          SELECT '%1$s', tenant_id, '%2$s', 1, id, object_key, %4$s, 'internal', 'T2_manual_upload',
              'manual_upload', '%3$s', jsonb_build_object('sourceSystem', 'manual', 'collectionMethod',
                'manual_upload', 'collector', jsonb_build_object('identity', 'test', 'version', '1',
                'principalId', '%3$s'), 'collectedAt', '2026-12-01T00:00:00Z', 'integrityHash', %4$s,
                'classification', 'internal', 'trustLevel', 'T2_manual_upload', 'pipeline',
                jsonb_build_object('malwareScan', 'clean', 'dlp', jsonb_build_object('recogniserVersion', '1.0.0',
                'outcome', 'clean'), 'scannerVersion', '1', 'parserVersion', '1', 'uploadId', '%1$s',
                'originalSha256', %4$s, 'intermediateSha256', %4$s), 'transformations', jsonb_build_array(
                jsonb_build_object('step', 'parse', 'tool', 'test', 'version', '1', 'at', '2026-12-01T00:00:00Z')))
            FROM psc.evidence_upload WHERE id = '%1$s';
        INSERT INTO psc.evidence_mapping (id, tenant_id, evidence_version_id, version_id, requirement_id)
          SELECT gen_random_uuid(), tenant_id, '%1$s', version_id, requirement_ids[1]
            FROM psc.evidence_upload WHERE id = '%1$s'
        """
            .formatted(upload, record, contributor, hash, assessmentId);
    try (var c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      c.createStatement().execute(sql);
      c.commit();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
    return record.toString();
  }

  /** A newer version took the place of all evidence of this company. */
  public void replaceEvidence() {
    try (var c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      c.createStatement()
          .execute(
              "SET LOCAL session_replication_role = replica; UPDATE psc.evidence_record"
                  + " SET current_version_no = 2 WHERE tenant_id = '"
                  + tenant.id()
                  + "'");
      c.commit();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Attaches new evidence to an exclusion that the AI proposed: it brings none itself. */
  public void support(String assessmentId, String reviewId) {
    String decision =
        Fixtures.text(
            "SELECT id::text FROM psc.scope_decision WHERE review_id = ?::uuid", reviewId);
    ok(
        manager
            .browser()
            .post(
                "/api/v1/assessments/"
                    + assessmentId
                    + "/scope-decisions/"
                    + decision
                    + "/evidence",
                "{\"evidenceIds\":[\"" + evidence(assessmentId, manager.userId()) + "\"]}"));
  }

  /** With this category; none is sent when it is null. An exclusion comes with evidence. */
  public static HttpResponse<String> scope(
      Actor by,
      String assessmentId,
      String component,
      String category,
      String decision,
      String justification) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("componentRef", component);
    if (category != null) {
      body.put("category", category);
    }
    body.put("decision", decision);
    body.put("justification", justification);
    if ("out".equals(decision)) {
      body.put("evidenceIds", List.of(evidence(assessmentId, by.userId())));
    }
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/scope-decisions",
            Passkey.json().writeValueAsString(body));
  }
}
