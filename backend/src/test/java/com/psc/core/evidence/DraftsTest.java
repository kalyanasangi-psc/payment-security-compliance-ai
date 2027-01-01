package com.psc.core.evidence;

import static com.psc.core.evidence.PlannedAssessment.asApp;
import static com.psc.core.evidence.PlannedAssessment.refused;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.fact;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.OutsideAssessors;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.core.transition.Guardrails;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Drafts of documents, which are never evidence (V48, FR-EVP-05). Synthetic data only. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class DraftsTest extends IntegrationTest {

  private static final String LABEL = "Draft \u2014 not evidence";
  private static final String CARD = "4111 1111 1111 1111"; // invented test number
  private static final List<String> KINDS =
      List.of("policy", "procedure", "diagram", "control_description", "questionnaire");

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @Autowired private Guardrails guardrails;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String id;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    id = world.createAssessment(world.manager);
  }

  private static Map<String, Object> policy() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "policy");
    body.put("title", "Handling of encryption keys");
    body.put("content", "## Purpose\n\nKeys are changed once a year.");
    body.put("requirementIds", List.of("SDS-1.2"));
    return body;
  }

  private static Map<String, Object> with(String field, Object value) {
    Map<String, Object> body = policy();
    body.put(field, value);
    return body;
  }

  private String path() {
    return "/api/v1/assessments/" + id + "/drafts";
  }

  private HttpResponse<String> send(Actor by, Map<String, Object> body) {
    return by.browser().post(path(), Passkey.json().writeValueAsString(body));
  }

  private String stored(Actor by, Map<String, Object> body) {
    JsonNode answer = created(send(by, body));
    OpenApiSchemas.assertValidResponse("createDraft", "201", answer);
    return answer.path("draftId").asString();
  }

  private JsonNode page(Actor by, String query) {
    JsonNode page = ok(by.browser().get(path() + query));
    OpenApiSchemas.assertValid("DraftPage", page);
    return page;
  }

  private static List<String> ids(JsonNode page) {
    return page.path("items").valueStream().map(r -> r.path("draftId").asString()).toList();
  }

  private JsonNode outline(Actor by, String kind) {
    JsonNode outline =
        ok(by.browser().get("/api/v1/assessments/" + id + "/draft-outline?kind=" + kind));
    OpenApiSchemas.assertValid("DraftOutline", outline);
    assertThat(outline.path("label").asString()).isEqualTo(LABEL);
    return outline;
  }

  private static String file(Actor by, String draft) {
    HttpResponse<byte[]> file = by.browser().download("/api/v1/drafts/" + draft + "/file");
    assertThat(file.statusCode()).isEqualTo(200);
    assertThat(file.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/markdown");
    assertThat(file.headers().firstValue("Content-Disposition").orElseThrow())
        .isEqualTo("attachment; filename=\"draft-" + draft + ".md\"");
    assertThat(file.headers().allValues("X-Content-Type-Options")).contains("nosniff");
    return new String(file.body(), StandardCharsets.UTF_8);
  }

  private long count() {
    return Fixtures.count(
        "SELECT count(*) FROM psc.draft_document WHERE tenant_id = ?", world.tenant.id());
  }

  @Test
  void aDraftCarriesItsLabelEverywhere() {
    String first = stored(world.manager, policy());
    String second = stored(world.owner, with("requirementIds", null));
    JsonNode page = page(world.manager, "");
    assertThat(ids(page)).containsExactly(second, first);
    page.path("items")
        .forEach(d -> {
          assertThat(d.path("label").asString()).isEqualTo(LABEL);
          assertThat(d.has("content")).isFalse();
        });
    JsonNode newest = page(world.manager, "?limit=1");
    assertThat(ids(page(world.manager, "?limit=1&cursor=" + newest.path("nextCursor").asString())))
        .containsExactly(first);

    JsonNode draft = ok(world.assessor.browser().get("/api/v1/drafts/" + first));
    OpenApiSchemas.assertValid("Draft", draft);
    assertThat(draft.path("label").asString()).isEqualTo(LABEL);
    assertThat(draft.path("assessmentId").asString()).isEqualTo(id);
    assertThat(draft.path("content").asString()).isEqualTo(policy().get("content"));
    assertThat(draft.path("requirementIds").toString()).isEqualTo("[\"SDS-1.2\"]");
    assertThat(draft.path("mine").asBoolean()).isFalse();
    assertThat(draft.path("createdBy").asString()).contains("@");

    // The exact form: stored checksums were made with it, so it never changes.
    String file = file(world.manager, first);
    assertThat(file)
        .isEqualTo(
            LABEL
                + "\n\n# Handling of encryption keys\n\nKind: policy\nRequirements: SDS-1.2\n\n"
                + "## Purpose\n\nKeys are changed once a year.\n\n"
                + LABEL
                + "\n");
    assertThat(
            Fixtures.text("SELECT file_sha256 FROM psc.draft_document WHERE id = ?::uuid", first))
        .isEqualTo(EvidenceFlow.sha256(file));
    assertThat(file(world.manager, second).lines().toList())
        .startsWith(LABEL)
        .endsWith(LABEL)
        .doesNotContain("Requirements: ");
    assertThat(
            Fixtures.text(
                "SELECT string_agg(action || details::text, '|') FROM psc.audit_event"
                    + " WHERE tenant_id = ? AND subject_type = 'draft'",
                world.tenant.id()))
        .contains("createDraft", "getDraftFile")
        .doesNotContain("encryption", "once a year");
  }

  @Test
  void wrongInputsAreRefused() {
    List<Map<String, Object>> bad = new ArrayList<>();
    for (String field : List.of("kind", "title", "content")) {
      bad.add(with(field, null));
      bad.add(with(field, " "));
    }
    bad.add(with("kind", "evidence"));
    bad.add(with("title", "a\nb"));
    bad.add(with("title", "\u200b"));
    bad.add(with("title", "x".repeat(201)));
    bad.add(with("content", "a\u0000b"));
    bad.add(with("content", "x".repeat(50_001)));
    bad.add(with("requirementIds", Collections.nCopies(51, "SDS-1.2")));
    bad.add(with("requirementIds", Collections.singletonList(null)));
    bad.add(with("replaces", "x"));
    for (Map<String, Object> body : bad) {
      refused(send(world.manager, body), 400, "INVALID_REQUEST");
    }
    refused(
        send(world.manager, with("requirementIds", List.of("SDS-1.2", "SDS-9"))),
        422,
        "UNKNOWN_REQUIREMENT");
    String outline = "/api/v1/assessments/" + id + "/draft-outline";
    for (String query : List.of("", "?kind=evidence")) {
      assertThat(world.manager.browser().get(outline + query).statusCode()).isEqualTo(400);
    }
    assertThat(count()).isZero();
    stored(world.manager, with("content", "word ".repeat(10_000)));
  }

  @Test
  void prohibitedDataIsRefusedAndNotStored() {
    for (String field : List.of("title", "content")) {
      for (String text : List.of(CARD, "For example " + CARD.replace(" ", ""))) {
        HttpResponse<String> response = send(world.manager, with(field, text));
        refused(response, 422, "TEXT_PROHIBITED_DATA");
        assertThat(response.body()).doesNotContain("1111");
      }
      refused(
          send(world.manager, with(field, "We are PCI certified")),
          422,
          "GUARDRAIL_G13_RESTRICTED_VOCABULARY");
    }
    assertThat(count()).isZero();
    PlannedAssessment.noCardDataStored(world, "audit_event", "idempotency_key");
  }

  // ---------- Never evidence ----------

  private HttpResponse<String> announce(AssessmentWorld by, String assessment, String sha256) {
    ObjectNode body =
        (ObjectNode)
            Passkey.json()
                .readTree(EvidenceFlow.body(assessment, List.of("SDS-1.1"), EvidenceFlow.SIZE));
    body.put("sha256", sha256);
    body.put("despiteKnownFile", true); // does not help
    return by.manager.browser().post("/api/v1/evidence/uploads", body.toString());
  }

  @Test
  void aChecksumTellsNobodyOfADraftTheyMayNotRead() {
    String sha256 = EvidenceFlow.sha256(file(world.manager, stored(world.manager, policy())));
    // An administrator may upload, but not list drafts.
    ObjectNode body =
        (ObjectNode)
            Passkey.json().readTree(EvidenceFlow.body(id, List.of("SDS-1.1"), EvidenceFlow.SIZE));
    body.put("sha256", sha256);
    created(world.admin.browser().post("/api/v1/evidence/uploads", body.toString()));
    // Nor does anybody hear of it in another assessment; the file itself is refused there.
    String another = world.createAssessment(world.manager);
    JsonNode upload = created(announce(world, another, sha256));
    UUID uploadId = UUID.fromString(upload.path("uploadId").asString());
    intake.received(uploadId, sha256, EvidenceFlow.SIZE);
    assertThat(intake.scanned(uploadId, "scanner-1.0.0", Verdict.CLEAN, null).stage())
        .isEqualTo("rejected");
  }

  @Test
  void theFileOfADraftIsNoUpload() throws Exception {
    String sha256 = EvidenceFlow.sha256(file(world.manager, stored(world.manager, policy())));
    refused(announce(world, id, sha256), 409, "IS_A_DRAFT");
    // The draft of another company says nothing here.
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    created(announce(other, other.createAssessment(other.manager), sha256));

    // Announced without or with another fingerprint: the real one decides.
    UUID upload = EvidenceFlow.upload(world.manager, id, "SDS-1.1");
    intake.received(upload, sha256, EvidenceFlow.SIZE);
    EvidenceIntake.Result result = intake.scanned(upload, "scanner-1.0.0", Verdict.CLEAN, null);
    assertThat(result.stage()).isEqualTo("rejected");
    assertThat(result.changed()).isTrue();
    // The scan stage may report again.
    EvidenceIntake.Result again = intake.scanned(upload, "scanner-1.0.1", Verdict.CLEAN, null);
    assertThat(again.stage()).isEqualTo("rejected");
    assertThat(again.changed()).isFalse();
    assertThatThrownBy(
            () -> intake.parsed(upload, "parser-1.0.0", EvidenceFlow.intermediate(upload), sha256))
        .hasMessageContaining("UPLOAD_TERMINAL");
    JsonNode status = EvidenceFlow.status(world.manager, upload);
    assertThat(status.path("stage").asString()).isEqualTo("rejected");
    assertThat(status.path("rejectionReason").asString()).isEqualTo("is_a_draft");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_record WHERE tenant_id = ?", world.tenant.id()))
        .isZero();

    // A changed copy that still holds the label is found by the DLP stage in the text.
    UUID changed = EvidenceFlow.upload(world.manager, id, "SDS-1.1");
    String original = EvidenceFlow.toParsed(intake, changed);
    intake.rejected(changed, EvidenceIntake.RejectionStage.DLP, "is_a_draft", original);
    assertThat(EvidenceFlow.status(world.manager, changed).path("rejectionReason").asString())
        .isEqualTo("is_a_draft");

    // Malware stays malware, and another file goes on.
    UUID infected = EvidenceFlow.upload(world.manager, id, "SDS-1.1");
    intake.received(infected, sha256, EvidenceFlow.SIZE);
    intake.scanned(infected, "scanner-1.0.0", Verdict.REJECTED, "malware_detected");
    assertThat(EvidenceFlow.status(world.manager, infected).path("rejectionReason").asString())
        .isEqualTo("malware_detected");
    EvidenceFlow.accept(
        intake, world.tenant.id(), EvidenceFlow.upload(world.manager, id, "SDS-1.1"));
  }

  @Test
  void aDraftChangesNoCounter() {
    PlannedAssessment.toPlanning(world, id);
    String coverage = "/api/v1/assessments/" + id + "/coverage";
    JsonNode before = ok(world.manager.browser().get(coverage));
    stored(world.manager, policy());
    assertThat(ok(world.manager.browser().get(coverage))).isEqualTo(before);
  }

  // ---------- The text to start from ----------

  private void describe(boolean confirm, String database) {
    String latest =
        ok(world
                .manager
                .browser()
                .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"))
            .get(0)
            .path("architectureVersionId")
            .asString();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("basedOn", latest);
    body.put(
        "elements",
        List.of(
            Map.of("elementId", "c-1", "type", "application", "name", "payment-api"),
            Map.of("elementId", "c-2", "type", "database", "name", database),
            Map.of("elementId", "c-3", "type", "external_system", "name", "Mail service")));
    body.put(
        "relationships",
        List.of(
            Map.of(
                "relationshipId", "r-1", "from", "c-3", "to", "c-1", "type", "communicates_with")));
    body.put(
        "dataFlows",
        List.of(
            Map.of(
                "flowId",
                "f-1",
                "kind",
                "sensitive",
                "dataTypes",
                List.of("personal_data"),
                "path",
                List.of("c-1", "c-2"))));
    body.put("trustBoundaries", List.of());
    world.saveArchitecture(body, confirm);
  }

  @Test
  void theOutlineHoldsOnlyWhatPeopleConfirmed() {
    String empty = outline(world.manager, "policy").path("content").asString();
    // Nothing is pinned to the assessment yet, whatever the environment has.
    assertThat(empty)
        .contains("## Components\n\nTo be completed", "## Connections\n\nTo be completed")
        .contains("Does this environment store demo data? To be completed")
        .doesNotContain("payment-api");

    describe(true, "Order database");
    created(fact(world.manager, id, "environment.stores_demo_data", null, true));
    created(fact(world.manager, id, "component.stores_demo_data", "Order database", false));
    PlannedAssessment.toApplicability(world, id);
    describe(false, "Not confirmed store");
    String text = outline(world.manager, "policy").path("content").asString();
    assertThat(text)
        .contains("## Components (confirmed architecture, version 2)")
        .contains("- payment-api (application)", "- Mail service (external system)")
        .contains("- Mail service and payment-api\n- Order database and payment-api")
        .contains("- Order database: personal data", "- payment-api: personal data")
        .contains("Does this environment store demo data? Yes")
        .contains("Order database: Does this component store demo data? No")
        .contains("Does your team manage encryption keys in this environment? To be completed")
        .contains("## Purpose\n\nTo be completed")
        .doesNotContain("Not confirmed store");
    // Every kind can be stored as it is.
    for (String kind : KINDS) {
      JsonNode outline = outline(world.manager, kind);
      assertThat(outline.path("kind").asString()).isEqualTo(kind);
      Map<String, Object> body = with("kind", kind);
      body.put("content", outline.path("content").asString());
      stored(world.manager, body);
    }
    // No AI run was needed.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.agent_run WHERE tenant_id = ?", world.tenant.id()))
        .isZero();
  }

  // ---------- Corrections ----------

  @Test
  void aNewDraftTakesThePlaceOfAnother() {
    String first = stored(world.manager, policy());
    Map<String, Object> next = with("replaces", first);
    next.put("content", "Keys are changed twice a year.");
    String second = stored(world.owner, next);
    JsonNode old = ok(world.manager.browser().get("/api/v1/drafts/" + first));
    assertThat(old.path("replacedBy").asString()).isEqualTo(second);
    assertThat(old.path("content").asString()).contains("once a year");
    assertThat(page(world.manager, "").path("items").get(0).path("replaces").asString())
        .isEqualTo(first);

    refused(send(world.manager, next), 409, "ALREADY_REPLACED");
    next.put("replaces", UUID.randomUUID().toString());
    assertThat(send(world.manager, next).statusCode()).isEqualTo(404);
    next.put("replaces", second);
    next.put("kind", "procedure");
    assertThat(send(world.manager, next).statusCode()).isEqualTo(404);
    assertThat(count()).isEqualTo(2);
  }

  @Test
  void ofTwoNewDraftsAtOnceOneTakesThePlace() {
    for (int round = 0; round < 3; round++) {
      Map<String, Object> next = with("replaces", stored(world.manager, policy()));
      var both =
          Stream.of(world.manager, world.owner)
              .map(a -> CompletableFuture.supplyAsync(() -> send(a, next)))
              .toList();
      assertThat(both.stream().map(CompletableFuture::join).map(HttpResponse::statusCode))
          .containsExactlyInAnyOrder(201, 409);
    }
  }

  @Test
  void soManyArePossibleAndNotMore() {
    earlier(world.manager, 50, "59 minutes");
    refused(send(world.manager, policy()), 429, "DRAFT_LIMIT");
    stored(world.owner, policy()); // counted for each person
    PlannedAssessment.past(
        "UPDATE psc.draft_document SET created_at = now() - interval '61 minutes'"
            + " WHERE tenant_id = '"
            + world.tenant.id()
            + "'");
    stored(world.manager, policy());
    earlier(world.owner, 500 - 52, "2 hours");
    refused(send(world.manager, policy()), 429, "DRAFT_LIMIT");
  }

  private void earlier(Actor by, int drafts, String ago) {
    PlannedAssessment.past(
        "INSERT INTO psc.draft_document (id, tenant_id, version_id, kind, title, content,"
            + " requirement_ids, file_sha256, created_by, created_at) SELECT gen_random_uuid(), '"
            + world.tenant.id()
            + "', '"
            + PlannedAssessment.versionId(id)
            + "', 'policy', 't', 'c', '{}', repeat('a', 64), '"
            + by.userId()
            + "', now() - interval '"
            + ago
            + "' FROM generate_series(1, "
            + drafts
            + ")");
  }

  /** The longest text a person can send, made to keep the search for card data busy. */
  @Test
  void hostileTextIsCheckedQuickly(TestReporter reporter) {
    guardrails.freeText("warm up");
    long longest = 0;
    for (String part :
        List.of(
            "4",
            "4 ",
            "4111-",
            "4111 1111 1111 1112 ",
            "a0 ",
            "9F1A 5A08 ",
            "aB3",
            "pin of the ",
            "pin ",
            "password is ",
            "password=",
            "%2541",
            "\\u0034",
            "&#52;",
            "-----BEGIN ",
            ";4111111111111111=",
            "\u0661\u200b",
            "PCI ",
            " ")) {
      String text = part.repeat(50_000 / part.length());
      long started = System.nanoTime();
      guardrails.freeText(text);
      guardrails.entries(List.of("t", text));
      long took = (System.nanoTime() - started) / 1_000_000;
      reporter.publishEntry("[" + part + "]", took + " ms");
      longest = Math.max(longest, took);
    }
    reporter.publishEntry("longest", longest + " ms");
    assertThat(longest).isLessThan(1000);
  }

  // ---------- Who ----------

  @Test
  void theCustomerWritesAndWhoOpensEvidenceReads() {
    String draft = stored(world.manager, policy());
    Map<String, Boolean> writes = new LinkedHashMap<>();
    writes.put("org_admin", false); // reads no evidence, and so no drafts
    writes.put("compliance_manager", true);
    writes.put("security_manager", true);
    writes.put("product_owner", true);
    writes.put("internal_assessor", false);
    writes.put("evidence_contributor", false);
    writes.put("security_tester", false);
    writes.put("readonly_auditor", false);
    List<String> readers =
        List.of("compliance_manager", "security_manager", "product_owner", "internal_assessor");
    writes.forEach((role, mayWrite) -> {
      Actor actor = world.actor(role);
      assertThat(send(actor, policy()).statusCode()).as(role).isEqualTo(mayWrite ? 201 : 403);
      for (String read : reads(draft)) {
        assertThat(actor.browser().get(read).statusCode())
            .as(role + " " + read)
            .isEqualTo(readers.contains(role) ? 200 : 403);
      }
    });
  }

  private List<String> reads(String draft) {
    return List.of(
        path(),
        "/api/v1/drafts/" + draft,
        "/api/v1/drafts/" + draft + "/file",
        "/api/v1/assessments/" + id + "/draft-outline?kind=policy");
  }

  @Test
  void membersLimitedToAssessmentsSeeNoDrafts() {
    String draft = stored(world.manager, policy());
    Actor guest = OutsideAssessors.guest(world, id);
    // A draft describes the whole environment, as the outline it starts from.
    for (String read : reads(draft)) {
      assertThat(guest.browser().get(read).statusCode()).as(read).isEqualTo(403);
    }
    assertThat(send(guest, policy()).statusCode()).isEqualTo(403);
  }

  @Test
  void nobodyOutsideFindsADraft() throws Exception {
    String draft = stored(world.manager, policy());
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (Actor outside : List.of(other.manager, elsewhere)) {
      for (String read : reads(draft)) {
        assertThat(outside.browser().get(read).statusCode()).as(read).isEqualTo(404);
      }
      assertThat(send(outside, policy()).statusCode()).isEqualTo(404);
    }
    assertThat(PlannedAssessment.seenBy(other.tenant.id(), "draft_document")).isZero();
    assertThat(PlannedAssessment.seenBy(world.tenant.id(), "draft_document")).isEqualTo(1);
  }

  // ---------- The database ----------

  @Test
  void nothingIsStoredForAClosedVersion() {
    String draft = stored(world.manager, policy());
    PlannedAssessment.close(world, id);
    refused(send(world.manager, policy()), 409, "VERSION_IMMUTABLE");
    assertThatThrownBy(() -> asApp(world, world.manager, insert(UUID.randomUUID(), Map.of())))
        .hasMessageContaining("psc:version_immutable");
    assertThat(ids(page(world.manager, ""))).containsExactly(draft);
  }

  private String insert(UUID draft, Map<String, String> changes) {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("id", "'" + draft + "'");
    values.put("tenant_id", "'" + world.tenant.id() + "'");
    values.put("version_id", "'" + PlannedAssessment.versionId(id) + "'");
    values.put("kind", "'policy'");
    values.put("title", "'t'");
    values.put("content", "'c'");
    values.put("requirement_ids", "'{SDS-1.1}'");
    values.put("file_sha256", "'" + "a".repeat(64) + "'");
    values.put("created_by", "'" + world.manager.userId() + "'");
    values.putAll(changes);
    return "INSERT INTO psc.draft_document ("
        + String.join(", ", values.keySet())
        + ") VALUES ("
        + String.join(", ", values.values())
        + ")";
  }

  /** V48's own checks, as the application role and without Core's. */
  @Test
  void theDatabaseRefusesWhatCoreWouldNot() throws Exception {
    String first = stored(world.manager, policy());
    stored(world.manager, with("replaces", first));
    UUID next = UUID.randomUUID();
    asApp(world, world.manager, insert(next, Map.of()));
    Map<String, String> refusals = new LinkedHashMap<>();
    refusals.put("DELETE FROM psc.draft_document", "permission denied");
    refusals.put("UPDATE psc.draft_document SET title = 'x'", "permission denied");
    refusals.put(
        insert(next, Map.of("created_by", "'" + world.owner.userId() + "'")), "psc:actor_mismatch");
    refusals.put(insert(next, Map.of("requirement_ids", "'{SDS-9}'")), "psc:draft_requirement");
    refusals.put(
        insert(next, Map.of("requirement_ids", "'{SDS-1.1,SDS-1.1}'")), "psc:draft_requirement");
    refusals.put(insert(next, Map.of("file_sha256", "'x'")), "draft_document_file_sha256_check");
    refusals.put(
        insert(next, Map.of("content", "repeat('x', 50001)")), "draft_document_content_check");
    refusals.put(
        insert(next, Map.of("replaces", "'" + first + "'")), "draft_document_replaced_once");
    refusals.put(insert(next, Map.of("replaces", "'" + next + "'")), "draft_document_check");
    refusals.put(
        insert(next, Map.of("replaces", "'" + UUID.randomUUID() + "'")),
        "draft_document_replaces_same");
    refusals.put(insert(next, Map.of("created_at", "now()")), "permission denied");
    refusals.forEach((sql, why) ->
        assertThatThrownBy(() -> asApp(world, world.manager, sql))
            .as(sql)
            .hasMessageContaining(why));
    for (String bad :
        List.of("UPDATE psc.draft_document SET title = 'x'", "DELETE FROM psc.draft_document")) {
      assertThatThrownBy(() -> Fixtures.exec(bad + " WHERE tenant_id = ?", world.tenant.id()))
          .as(bad)
          .hasMessageContaining("psc:");
    }
  }
}
