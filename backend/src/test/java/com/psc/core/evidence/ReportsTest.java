package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.report;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Reports (V29, ADR-0023 amendment 1): what they say, who may make, read and approve them, and that
 * they never change. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class ReportsTest extends IntegrationTest {

  private static final String REQ = "SDS-1.2"; // T2, document review, 365 days
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
  private static final String TEXT =
      "{\"format\":\"csv\",\"units\":[{\"name\":\"r.csv\",\"format\":\"csv\","
          + "\"content\":[[\"key\",\"reviewed\"],[\"demo-1\",\"yes\"]]}]}";
  private static final List<String> TYPES =
      List.of(
          "compliance_gap_assessment",
          "remediation_plan",
          "requirement_applicability_matrix",
          "scope_assessment",
          "security_test_requirement",
          "executive_management");
  private static final List<String> FINDING_FIELDS =
      List.of(
          "finding_id",
          "standard",
          "requirement_id",
          "requirement_reference",
          "testing_procedures",
          "affected_components",
          "evidence",
          "rationale",
          "status",
          "security_impact",
          "recommendation",
          "closure_evidence",
          "retest",
          "human_review",
          "assessed_at");

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor contributor;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    contributor = world.actor("evidence_contributor");
  }

  // ---------- Steps ----------

  private static String json(Object value) {
    return Passkey.json().writeValueAsString(value);
  }

  private UUID read(boolean performed) {
    UUID evidence =
        EvidenceFlow.readable(intake, contributor, world.tenant.id(), assessmentId, TEXT, REQ);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("evidenceVersion", 1);
    body.put("definitionId", "SDS-EV-KEYREV");
    body.put("evidenceDate", TODAY.toString());
    body.put("procedureTypes", List.of("document_review"));
    body.put("answers", Map.of("performed", performed));
    HttpResponse<String> response =
        world
            .assessor
            .browser()
            .post("/api/v1/evidence/records/" + evidence + "/readings", json(body));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return evidence;
  }

  private void conclude(String dimension, String value, UUID evidence, String rationale) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", dimension);
    body.put("proposedValue", value);
    body.put("rationale", rationale);
    body.put("evidenceIds", List.of(evidence));
    ok(
        world
            .assessor
            .browser()
            .post(
                "/api/v1/assessments/" + assessmentId + "/requirements/" + REQ + "/proposals",
                json(body),
                Map.of(
                    "If-Match",
                    requirement(world.assessor, assessmentId, REQ).path("etag").asString())));
  }

  private void applicable() {
    ok(propose(world.manager, assessmentId, REQ, "applicability", "applicable", "In scope"));
  }

  private void measure(String recommendation) {
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessmentId);
    Map<String, Object> plan = new LinkedHashMap<>();
    plan.put("recommendation", recommendation);
    plan.put("securityImpact", "Old keys may stay in use.");
    plan.put("priority", "high");
    plan.put("affectedComponents", List.of("key-store"));
    plan.put("ownerUserId", contributor.userId());
    plan.put("dueDate", TODAY.plusDays(10).toString());
    plan.put("retestRequired", true);
    created(
        world
            .manager
            .browser()
            .post("/api/v1/findings/" + version + ":" + REQ + "/remediations", json(plan)));
  }

  private String make(Actor by, String type) {
    JsonNode body = created(report(by, assessmentId, type));
    OpenApiSchemas.assertValidResponse("generateReport", "201", body);
    return body.path("reportId").asString();
  }

  private static JsonNode get(Actor by, String id) {
    JsonNode detail = ok(by.browser().get("/api/v1/reports/" + id));
    OpenApiSchemas.assertValid("ReportDetail", detail);
    return detail;
  }

  private static byte[] file(Actor by, String id, String format) {
    HttpResponse<byte[]> response =
        by.browser().download("/api/v1/reports/" + id + "/content?format=" + format);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Disposition").orElseThrow())
        .isEqualTo("attachment; filename=\"report-" + id + "." + format + "\"");
    assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
    return response.body();
  }

  private static String pdf(byte[] file) throws Exception {
    try (var document = Loader.loadPDF(file)) {
      return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
    }
  }

  private static String xlsx(byte[] file) throws Exception {
    StringBuilder all = new StringBuilder();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
      while (zip.getNextEntry() != null) {
        all.append(new String(zip.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    return all.toString();
  }

  private static JsonNode section(JsonNode detail, String id) {
    return detail
        .path("content")
        .path("sections")
        .valueStream()
        .filter(s -> id.equals(s.path("sectionId").asString()))
        .findFirst()
        .orElseThrow();
  }

  private static JsonNode finding(JsonNode detail, String requirementId) {
    return section(detail, "findings")
        .path("items")
        .valueStream()
        .filter(i -> i.path("title").asString().startsWith(requirementId + ":"))
        .findFirst()
        .orElseThrow();
  }

  private static String value(JsonNode fields, String name) {
    return fields
        .valueStream()
        .filter(f -> name.equals(f.path("name").asString()))
        .map(f -> f.path("value").asString())
        .findFirst()
        .orElseThrow();
  }

  private static String code(HttpResponse<String> response) {
    JsonNode body = Json.read(response.body());
    JsonNode violations = body.path("violations");
    return violations.isEmpty()
        ? body.path("code").asString()
        : violations.get(0).path("code").asString();
  }

  // ---------- What a report says ----------

  @Test
  void everyFindingHasAllFieldsInEveryFormat() throws Exception {
    applicable();
    UUID evidence = read(false);
    conclude("finding", "not_satisfied", evidence, "The key review is missing.");
    measure("Review all keys\nand record it.");
    String id = make(world.manager, "compliance_gap_assessment");
    JsonNode detail = get(world.owner, id);

    JsonNode fields = finding(detail, REQ).path("fields");
    assertThat(fields.valueStream().map(f -> f.path("name").asString()).toList())
        .containsExactlyElementsOf(FINDING_FIELDS);
    assertThat(fields.valueStream().map(f -> f.path("value").asString()).toList())
        .allSatisfy(v -> assertThat(v).isNotBlank());
    assertThat(value(fields, "rationale")).isEqualTo("The key review is missing.");
    assertThat(value(fields, "recommendation")).isEqualTo("Review all keys\nand record it.");
    assertThat(value(fields, "requirement_reference")).startsWith("SDS-STD 1.0");
    assertThat(value(fields, "status"))
        .isEqualTo("Not satisfied, waiting for acceptance (Potential weakness)");
    assertThat(value(fields, "human_review")).isEqualTo("Not accepted by a second person");
    // A requirement nobody looked at is named as such, never left out.
    JsonNode untouched = finding(detail, "SDS-1.1").path("fields");
    assertThat(untouched.size()).isEqualTo(FINDING_FIELDS.size());
    assertThat(value(untouched, "assessed_at")).isEqualTo("Not assessed yet");
    assertThat(section(detail, "results").path("table").path("rows").size())
        .isEqualTo(
            ok(world.owner.browser().get("/api/v1/assessments/" + assessmentId + "/requirements"))
                .path("items")
                .size());

    JsonNode about = detail.path("content").path("about");
    for (String name :
        List.of("standard", "pack", "rules_runtime", "scope", "requirements", "created_by")) {
      assertThat(value(about, name)).as(name).isNotBlank();
    }
    assertThat(detail.path("content").path("limitations").toString())
        .contains("not been accepted by a second person");

    // The same in every format, with the label and the statement.
    String sha256 = detail.path("report").path("contentSha256").asString();
    String text = pdf(file(world.owner, id, "pdf"));
    String sheet = xlsx(file(world.owner, id, "xlsx"));
    String raw = new String(file(world.owner, id, "json"), StandardCharsets.UTF_8);
    for (String output : List.of(text, sheet, raw)) {
      assertThat(output)
          .contains("The key review is missing.", "Not satisfied, waiting for acceptance", sha256)
          .contains("It is no certification and no official assessment result.");
    }
    assertThat(text).contains("Internal readiness assessment", "Page 1 of ");
    assertThat(sheet).contains("Internal readiness assessment");
    JsonNode parsed = Json.read(raw);
    OpenApiSchemas.assertValid("ReportFile", parsed);
    assertThat(parsed.path("content")).isEqualTo(detail.path("content"));
    // The checksum is that of the content as it is in the file.
    String content =
        raw.substring(raw.indexOf("\"content\":") + "\"content\":".length(), raw.length() - 1);
    assertThat(
            HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(content.getBytes(StandardCharsets.UTF_8))))
        .isEqualTo(sha256);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'getReportContent'"
                    + " AND subject_id = ? AND details ->> 'contentSha256' = ?",
                id,
                sha256))
        .isEqualTo(3);
  }

  /** FR-VAL-06: "satisfied" is final only after a second person accepted it. */
  @Test
  void aResultNobodyAcceptedIsNotShownAsSatisfied() throws Exception {
    applicable();
    UUID evidence = read(true);
    conclude("evidenceValidation", "sufficient", evidence, "Enough");
    conclude("finding", "satisfied", evidence, "The review was done.");
    assertThat(requirement(world.owner, assessmentId, REQ).path("finding").asString())
        .isEqualTo("satisfied");
    JsonNode waiting = get(world.owner, make(world.manager, "compliance_gap_assessment"));
    assertThat(row(waiting)).contains("Waiting for acceptance").doesNotContain("Satisfied");
    assertThat(section(waiting, "summary").toString()).doesNotContain("\"Satisfied\"");

    HttpResponse<String> accepted = AssessmentWorld.accept(world.assessor2, assessmentId, REQ);
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(row(get(world.owner, make(world.manager, "compliance_gap_assessment"))))
        .contains("Satisfied");
  }

  private static List<String> row(JsonNode detail) {
    return section(detail, "results")
        .path("table")
        .path("rows")
        .valueStream()
        .filter(r -> REQ.equals(r.get(0).asString()))
        .findFirst()
        .orElseThrow()
        .valueStream()
        .map(JsonNode::asString)
        .toList();
  }

  @Test
  void everyTypeIsMadeInEveryFormat() throws Exception {
    applicable();
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'scoping'"
            + " WHERE assessment_id = ?::uuid",
        assessmentId);
    created(AssessmentWorld.scope(world.manager, assessmentId, "shop", "in", "It takes orders."));
    for (String type : TYPES) {
      String id = make(world.manager, type);
      JsonNode detail = get(world.owner, id);
      assertThat(detail.path("report").path("label").asString()).isEqualTo("internal_readiness");
      // The pack has no template for the tests; then the platform's own order counts.
      assertThat(detail.path("content").path("templateId").asString())
          .startsWith("security_test_requirement".equals(type) ? "" : "sds-");
      assertThat(pdf(file(world.owner, id, "pdf"))).contains("Internal readiness assessment");
      assertThat(xlsx(file(world.owner, id, "xlsx"))).contains("Internal readiness assessment");
    }
    JsonNode page = ok(world.owner.browser().get(base() + "?limit=2"));
    OpenApiSchemas.assertValid("ReportPage", page);
    assertThat(page.path("items").get(0).path("reportType").asString())
        .isEqualTo("executive_management");
    List<String> types = new ArrayList<>();
    String cursor = "";
    for (int i = 0; i < 3; i++) {
      page = ok(world.owner.browser().get(base() + "?limit=2" + cursor));
      page.path("items").forEach(r -> types.add(r.path("reportType").asString()));
      cursor = "&cursor=" + page.path("nextCursor").asString("");
    }
    assertThat(types).containsExactlyElementsOf(TYPES.reversed());
    assertThat(page.path("nextCursor").isNull()).isTrue();
  }

  /** Every test with its requirements and all 14 attributes; what nobody said is unknown. */
  @Test
  void theTestsOfTheStandardAreReported() throws Exception {
    world = new AssessmentWorld(port, artifacts.resolve("tests"), "sds-1", PackFixtures::testable);
    assessmentId = world.createAssessment(world.manager);
    applicable();
    JsonNode detail = get(world.owner, make(world.manager, "security_test_requirement"));
    JsonNode tests = detail.path("content").path("sections").get(0).path("items");
    // As many as the pack defines.
    assertThat(tests.valueStream().map(t -> t.path("title").asString()).toList())
        .containsExactly("SDS-T-TLS", "SDS-T-ATTACK");
    for (JsonNode test : tests) {
      List<String> names = new ArrayList<>();
      test.path("fields")
          .forEach(f -> {
            names.add(f.path("name").asString());
            assertThat(f.path("value").asString()).as(f.toString()).isNotBlank();
          });
      assertThat(names)
          .containsExactly(
              "requirements",
              "state",
              "objective",
              "targets",
              "methodology",
              "frequency",
              "tools",
              "network_perspective",
              "credentials",
              "prerequisites",
              "automation_feasibility",
              "tester_qualifications",
              "existing_coverage",
              "authorization",
              "laboratory_involvement",
              "retesting");
      assertThat(value(test.path("fields"), "targets")).isEqualTo("Unknown");
      assertThat(value(test.path("fields"), "requirements")).startsWith("SDS-");
    }
    assertThat(tests.valueStream().map(t -> value(t.path("fields"), "state")).toList())
        .containsExactly("Needed, not planned yet", "Cannot be done");
    // Nobody reviewed anything here.
    assertThat(detail.path("content").toString()).doesNotContain("Closed after the internal");
  }

  /** Names people chose elsewhere must not make a claim on a page with our label (FR-REP-06). */
  @Test
  void aReportMakesNoClaims() throws Exception {
    Fixtures.exec(
        "UPDATE psc.assessment SET name = 'PCI compliant shop' WHERE id = ?::uuid", assessmentId);
    applicable();
    UUID evidence = read(false);
    conclude("finding", "not_satisfied", evidence, "=HYPERLINK(\"http://x.test\";\"a\")");
    measure("<script>alert(1)</script> http://x.test/a");
    String id = make(world.manager, "compliance_gap_assessment");
    JsonNode detail = get(world.owner, id);
    assertThat(value(detail.path("content").path("about"), "assessment"))
        .startsWith("[Name not shown");
    assertThat(detail.toString()).doesNotContain("PCI compliant");
    // Text stays text.
    String sheet = xlsx(file(world.owner, id, "xlsx"));
    assertThat(sheet)
        .contains(">'=HYPERLINK(", "&lt;script&gt;")
        .doesNotContain(">=HYPERLINK", "<script>", "<f>", "<hyperlink");
    byte[] file = file(world.owner, id, "pdf");
    try (var document = Loader.loadPDF(file)) {
      assertThat(document.getDocumentCatalog().getOpenAction()).isNull();
      assertThat(document.getDocumentCatalog().getNames()).isNull();
      for (var page : document.getPages()) {
        assertThat(page.getAnnotations()).isEmpty();
      }
    }
    assertThat(pdf(file)).contains("<script>alert(1)</script>");
  }

  /** Nothing undecided, refused or withdrawn is shown as if it counted. */
  @Test
  void whatIsNotDecidedIsNamedAsSuch() {
    JsonNode fresh = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(value(fresh.path("content").path("about"), "requirements"))
        .contains("0 apply, 0 do not apply")
        .doesNotContain(" 0 not decided");
    assertThat(fresh.path("content").path("limitations").toString())
        .contains("may or may not apply");

    String reason = "It has no access to the payment data and is not connected to it.";
    ok(propose(world.manager, assessmentId, REQ, "applicability", "not_applicable", reason));
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'scoping'"
            + " WHERE assessment_id = ?::uuid",
        assessmentId);
    created(AssessmentWorld.scope(world.manager, assessmentId, "shop", "in", "It takes orders."));
    created(AssessmentWorld.scope(world.manager, assessmentId, "wiki", "out", reason));
    JsonNode pending = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(value(pending.path("content").path("about"), "requirements"))
        .contains("0 apply, 0 do not apply");
    assertThat(value(pending.path("content").path("about"), "scope"))
        .isEqualTo(
            "1 component(s) in scope, 0 out of scope, 1 waiting for approval to be out of scope,"
                + " 0 where that was refused");
    assertThat(pending.path("content").path("limitations").toString())
        .contains("out of scope without an approval");
    assertThat(pending.path("content").path("sections").toString()).contains(reason);
  }

  @Test
  void aWithdrawnOrRefusedConclusionDoesNotExplainTheResult() {
    applicable();
    UUID evidence = read(true);
    // Not allowed before the evidence is found sufficient.
    conclude("finding", "satisfied", evidence, "All keys were reviewed.");
    JsonNode lowered =
        finding(get(world.owner, make(world.manager, "compliance_gap_assessment")), REQ)
            .path("fields");
    assertThat(value(lowered, "rationale"))
        .contains("All keys were reviewed.", "Proposed was: Satisfied", "is not the result");

    conclude("evidenceValidation", "sufficient", evidence, "Enough");
    conclude("finding", "satisfied", evidence, "The review was done.");
    read(false); // Contradicts it, so Core reopens the finding.
    JsonNode reopened =
        finding(get(world.owner, make(world.manager, "compliance_gap_assessment")), REQ)
            .path("fields");
    assertThat(value(reopened, "rationale"))
        .startsWith("The earlier conclusion no longer counts")
        .doesNotContain("The review was done");
    assertThat(value(reopened, "assessed_at")).isEqualTo("The earlier result no longer counts");
  }

  /** What an AI wrote stays marked after somebody approved it. */
  @Test
  void anApprovedConclusionKeepsItsOrigin() {
    applicable();
    Fixtures.asBefore(
        "INSERT INTO psc.status_proposal (id, tenant_id, version_id, requirement_id, dimension,"
            + " proposed_value, rationale, source, author_id, verdict, resulting_value, created_at)"
            + " SELECT gen_random_uuid(), s.tenant_id, s.version_id, s.requirement_id, 'finding',"
            + " s.finding, x.why, x.source, x.who::uuid, 'allowed', s.finding, now() + x.later"
            + " FROM psc.requirement_status s JOIN psc.assessment_version v ON v.id = s.version_id,"
            + " (VALUES ('The log shows it.', 'ai', NULL, interval '1 second'),"
            + " ('Agreed.', 'review', '"
            + world.assessor2.userId()
            + "', interval '2 seconds')) AS x (why, source, who, later)"
            + " WHERE v.assessment_id = ?::uuid AND s.requirement_id = '"
            + REQ
            + "'",
        assessmentId);
    String id = make(world.manager, "compliance_gap_assessment");
    JsonNode detail = get(world.owner, id);
    assertThat(value(finding(detail, REQ).path("fields"), "rationale"))
        .isEqualTo("Written by AI: The log shows it.\nReviewer: Agreed.");
    // One text of an AI is enough, also without a section of its own.
    assertThat(detail.path("report").path("label").asString()).isEqualTo("ai_generated_draft");
    String review = Json.read(ask(world.manager, id).body()).path("reviewId").asString();
    assertThat(ok(world.manager2.browser().get("/api/v1/reviews/" + review)).path("details"))
        .anyMatch(d -> "ai_generated_draft".equals(d.path("value").asString()));
    // A type without such a text is none.
    assertThat(
            get(world.owner, make(world.manager, "scope_assessment"))
                .path("report")
                .path("label")
                .asString())
        .isEqualTo("internal_readiness");
  }

  /** Who wrote a text decides, not what it says. */
  @Test
  void aPersonWhoQuotesTheAiMakesNoDraft() throws Exception {
    applicable();
    conclude("finding", "not_satisfied", read(false), "It said \"Written by AI: no log\".");
    JsonNode detail = get(world.owner, make(world.manager, "compliance_gap_assessment"));
    assertThat(detail.path("content").toString()).contains("Written by AI: no log");
    assertThat(detail.path("report").path("label").asString()).isEqualTo("internal_readiness");
  }

  /** Why something does not apply is often the AI's own text. */
  @Test
  void anApplicabilityReasonOfTheAiIsMarked() {
    applicable();
    reason("It stores data.", "ai", 1);
    JsonNode detail = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(detail.path("content").toString()).contains("Written by AI: It stores data.");
    assertThat(detail.path("report").path("label").asString()).isEqualTo("ai_generated_draft");
  }

  /** An approval repeats the approved reason; that does not make the reviewer its author. */
  @Test
  void anApprovedReasonOfTheAiStaysMarked() {
    applicable();
    reason("It stores data.", "ai", 1);
    reason("It stores data.", "review", 2);
    JsonNode detail = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(detail.path("content").toString()).contains("Written by AI: It stores data.");
    assertThat(detail.path("report").path("label").asString()).isEqualTo("ai_generated_draft");
    // Who was approved counts, not who said the same before.
    reason("It stores data.", "human", 3);
    reason("It stores data.", "review", 4);
    detail = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(detail.path("report").path("label").asString()).isEqualTo("internal_readiness");
    reason("I looked at the systems myself.", "review", 5);
    detail = get(world.owner, make(world.manager, "requirement_applicability_matrix"));
    assertThat(detail.path("content").toString())
        .contains("I looked at the systems myself.")
        .doesNotContain("Written by AI");
  }

  private void reason(String text, String source, int seconds) {
    Fixtures.asBefore(
        "INSERT INTO psc.status_proposal (id, tenant_id, version_id, requirement_id, dimension,"
            + " proposed_value, rationale, source, author_id, verdict, resulting_value, created_at)"
            + " SELECT gen_random_uuid(), s.tenant_id, s.version_id, s.requirement_id,"
            + " 'applicability', s.applicability, ?, ?, ?::uuid, 'allowed', s.applicability,"
            + " now() + make_interval(secs => ?) FROM psc.requirement_status s"
            + " JOIN psc.assessment_version v ON v.id = s.version_id"
            + " WHERE v.assessment_id = ?::uuid AND s.requirement_id = ?",
        text,
        source,
        !"ai".equals(source) ? world.assessor.userId().toString() : null,
        seconds,
        assessmentId,
        REQ);
  }

  /** Invisible characters cannot carry a claim or a card number past the checks. */
  @Test
  void whatIsCheckedIsWhatPeopleSee() {
    String etag = requirement(world.assessor, assessmentId, REQ).path("etag").asString();
    for (String hidden : List.of("\u200B", "\u00AD", "\u0007", "\uE000", "\uFE0F")) {
      for (String text :
          List.of("PCI com" + hidden + "pliant", "4111 1111" + hidden + " 1111 1111")) {
        HttpResponse<String> refused =
            propose(world.manager, assessmentId, REQ, "applicability", "applicable", text);
        assertThat(refused.statusCode()).as(json(text)).isEqualTo(422);
      }
    }
    assertThat(requirement(world.assessor, assessmentId, REQ).path("etag").asString())
        .isEqualTo(etag);
    // Text from before this check is made visible first, so the report is refused.
    Fixtures.exec(
        "UPDATE psc.assessment SET name = 'PCI com\u200Bpliant shop' WHERE id = ?::uuid",
        assessmentId);
    JsonNode detail = get(world.owner, make(world.manager, "scope_assessment"));
    assertThat(value(detail.path("content").path("about"), "assessment"))
        .startsWith("[Name not shown");
  }

  /** Past the triggers, which keep a measure from being rewritten like this. */
  private void overwrite(String assignment) throws SQLException {
    try (Connection c = Fixtures.superuser();
        Statement sql = c.createStatement()) {
      sql.execute("SET session_replication_role = replica");
      assertThat(
              sql.executeUpdate(
                  "UPDATE psc.remediation SET "
                      + assignment
                      + " WHERE assessment_id = '"
                      + assessmentId
                      + "'"))
          .isEqualTo(1);
    }
  }

  @Test
  void theLinesOfAListAreNotReadAsOneNumber() throws Exception {
    applicable();
    conclude("finding", "not_satisfied", read(false), "The key review is missing");
    // Together their digits pass the test of a card number; each is an ordinary address.
    List<String> parts = List.of("192.168.10.21", "192.168.10.22", "192.168.10.23");
    assertThat(DlpRuleset.packaged().prohibited(String.join("\n", parts))).isTrue();
    measure("Rotate the keys");
    overwrite("affected_components = string_to_array('" + String.join(",", parts) + "', ',')");
    String id = make(world.manager, "compliance_gap_assessment");
    assertThat(value(finding(get(world.owner, id), REQ).path("fields"), "affected_components"))
        .isEqualTo(String.join("\n", parts));
    // A claim spread over the lines of an old list is still none the report may make.
    overwrite("affected_components = ARRAY['PCI', 'certified']");
    id = make(world.manager, "compliance_gap_assessment");
    assertThat(value(finding(get(world.owner, id), REQ).path("fields"), "affected_components"))
        .doesNotContain("certified");
    overwrite("affected_components = ARRAY['db 41111111', '11111111']");
    id = make(world.manager, "compliance_gap_assessment");
    assertThat(value(finding(get(world.owner, id), REQ).path("fields"), "affected_components"))
        .doesNotContain("1111");
  }

  /**
   * Written before the stricter rules (A5): stays readable, and a new report leaves the value out.
   */
  @Test
  void anOldTextWithCardDataDoesNotStopANewReport() throws Exception {
    applicable();
    conclude("finding", "not_satisfied", read(false), "The key review is missing");
    measure("Rotate the keys");
    String card = "4111 1111 " + "1111 1111";
    overwrite("recommendation = 'Rotate, see " + card + " soon'");
    assertThat(
            ok(world.manager.browser().get("/api/v1/assessments/" + assessmentId + "/remediations"))
                .toString())
        .contains("Rotate, see");
    String id = make(world.manager, "compliance_gap_assessment");
    assertThat(value(finding(get(world.owner, id), REQ).path("fields"), "recommendation"))
        .contains("Rotate, see [REDACTED:pan] soon");
    assertThat(pdf(file(world.owner, id, "pdf"))).doesNotContain(card);
  }

  // ---------- Who ----------

  @Test
  void onlyTheRightPeopleMakeAndReadReports() throws Exception {
    String id = make(world.assessor, "scope_assessment");
    Actor auditor = world.actor("readonly_auditor");
    assertThat(get(auditor, id).path("report").path("mayRequestApproval").asBoolean()).isFalse();
    assertThat(file(auditor, id, "pdf")).isNotEmpty();
    assertThat(report(auditor, assessmentId, "scope_assessment").statusCode()).isEqualTo(403);
    assertThat(ask(auditor, id).statusCode()).isEqualTo(403);
    assertThat(ok(auditor.browser().get(base())).path("mayCreate").asBoolean()).isFalse();
    for (Actor other : List.of(contributor, world.admin)) {
      assertThat(report(other, assessmentId, "scope_assessment").statusCode()).isEqualTo(403);
      for (String path : paths(id)) {
        assertThat(other.browser().get(path).statusCode()).as(path).isEqualTo(403);
      }
    }
    // Another company, and somebody of another product of the same company.
    Actor stranger = new AssessmentWorld(port, artifacts, "sds-1").manager;
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (Actor outside : List.of(stranger, elsewhere)) {
      assertThat(report(outside, assessmentId, "scope_assessment").statusCode()).isEqualTo(404);
      assertThat(ask(outside, id).statusCode()).isEqualTo(404);
      for (String path : paths(id)) {
        assertThat(outside.browser().get(path).statusCode()).as(path).isEqualTo(404);
      }
    }
    // Reading the page shows the whole content too, so both are audited.
    for (String action : List.of("getReport", "getReportContent")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.audit_event WHERE action = ? AND subject_id = ?",
                  action,
                  id))
          .as(action)
          .isEqualTo(1);
    }
  }

  @Test
  void aDownloadNeedsAKnownFormat() throws Exception {
    String content = "/api/v1/reports/" + make(world.manager, "scope_assessment") + "/content";
    for (String query : List.of("", "?format=", "?format=docx")) {
      HttpResponse<String> refused = world.manager.browser().get(content + query);
      assertThat(refused.statusCode()).as(query + refused.body()).isEqualTo(400);
      JsonNode problem = Json.read(refused.body());
      OpenApiSchemas.assertValid("Problem", problem);
      assertThat(problem.path("code").asString()).isEqualTo("INVALID_REQUEST");
      assertThat(refused.body()).doesNotContain("Exception");
    }
  }

  private String base() {
    return "/api/v1/assessments/" + assessmentId + "/reports";
  }

  private List<String> paths(String id) {
    return List.of(
        base(), "/api/v1/reports/" + id, "/api/v1/reports/" + id + "/content?format=json");
  }

  private static HttpResponse<String> ask(Actor by, String id) {
    return by.browser().post("/api/v1/reports/" + id + "/approval-requests", "{}");
  }

  @Test
  void somebodyElseOfTheCustomerApprovesAReport() throws Exception {
    String id = make(world.manager, "scope_assessment");
    HttpResponse<String> asked = ask(world.owner, id);
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    String review = Json.read(asked.body()).path("reviewId").asString();
    assertThat(code(ask(world.owner, id))).isEqualTo("REVIEW_PENDING");
    assertThat(get(world.owner, id).path("report").path("approval").path("state").asString())
        .isEqualTo("pending");
    // Neither who made it, nor who asked, nor an assessor from outside.
    assertThat(decide(world.manager, review, "approve").statusCode()).isEqualTo(403);
    assertThat(decide(world.owner, review, "approve").statusCode()).isEqualTo(403);
    Actor external = world.actor("external_assessor");
    assertThat(decide(external, review, "approve").statusCode()).isIn(403, 404);
    JsonNode before = get(world.owner, id);
    JsonNode shown = ok(world.manager2.browser().get("/api/v1/reviews/" + review));
    assertThat(shown.toString()).contains("results_since", "unchanged");

    HttpResponse<String> approved = decide(world.manager2, review, "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
    JsonNode after = get(world.owner, id);
    assertThat(after.path("report").path("label").asString()).isEqualTo("customer_reviewed");
    assertThat(after.path("report").path("approval").path("state").asString())
        .isEqualTo("approved");
    assertThat(after.path("content")).isEqualTo(before.path("content"));
    assertThat(pdf(file(world.owner, id, "pdf")))
        .contains("Customer-reviewed report", "Reviewed by ")
        .doesNotContain("Internal readiness assessment");
    assertThat(code(ask(world.owner, id))).isEqualTo("REPORT_APPROVED");
  }

  @Test
  void aRejectedReportKeepsItsLabel() {
    String id = make(world.manager, "scope_assessment");
    String review = Json.read(ask(world.manager, id).body()).path("reviewId").asString();
    assertThat(decide(world.manager2, review, "reject").statusCode()).isEqualTo(200);
    JsonNode report = get(world.manager, id).path("report");
    assertThat(report.path("label").asString()).isEqualTo("internal_readiness");
    assertThat(report.path("approval").path("state").asString()).isEqualTo("rejected");
    assertThat(report.path("mayRequestApproval").asBoolean()).isTrue();
  }

  // ---------- Never changes ----------

  @Test
  void laterResultsDoNotChangeAReport() {
    String id = make(world.manager, "requirement_applicability_matrix");
    JsonNode before = get(world.owner, id);
    assertThat(before.path("report").path("resultsChanged").asBoolean()).isFalse();
    applicable();
    JsonNode after = get(world.owner, id);
    assertThat(after.path("report").path("resultsChanged").asBoolean()).isTrue();
    assertThat(after.path("content")).isEqualTo(before.path("content"));
  }

  @Test
  void aClosedVersionCanStillBeReportedAndApproved() {
    String closed = world.completeSds1();
    String id =
        created(report(world.manager, closed, "executive_management")).path("reportId").asString();
    JsonNode detail = get(world.owner, id);
    assertThat(value(detail.path("content").path("about"), "assessment_state"))
        .isEqualTo("Closed after the internal review");
    HttpResponse<String> asked = ask(world.manager, id);
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    HttpResponse<String> approved =
        decide(world.manager2, Json.read(asked.body()).path("reviewId").asString(), "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
  }

  @Test
  void badRequestsAndTooManyReportsAreRefused() {
    assertThat(report(world.manager, assessmentId, "attestation").statusCode()).isEqualTo(400);
    String id = make(world.manager, "scope_assessment");
    for (String format : List.of("docx", "html", "")) {
      assertThat(
              world
                  .owner
                  .browser()
                  .get("/api/v1/reports/" + id + "/content?format=" + format)
                  .statusCode())
          .isEqualTo(400);
    }
    // The same key makes one report.
    UUID key = UUID.randomUUID();
    String body = "{\"reportType\":\"scope_assessment\"}";
    String first = world.manager.browser().post(base(), body, key, true).body();
    assertThat(Json.read(world.manager.browser().post(base(), body, key, true).body()))
        .isEqualTo(Json.read(first));
    for (int i = 2; i < 20; i++) {
      make(world.manager, "scope_assessment");
    }
    HttpResponse<String> refused = report(world.manager, assessmentId, "scope_assessment");
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(code(refused)).isEqualTo("REPORT_LIMIT");
  }

  /** Many at once: never more than the limit, and nobody is locked out by reports made before. */
  @Test
  void theLimitsHoldAndLockNobodyOut() throws Exception {
    make(world.manager, "scope_assessment");
    try (var threads = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var answers = new ArrayList<java.util.concurrent.Future<Integer>>();
      for (int i = 0; i < 30; i++) {
        answers.add(
            threads.submit(
                () -> report(world.manager, assessmentId, "scope_assessment").statusCode()));
      }
      for (var answer : answers) {
        assertThat(answer.get()).isIn(201, 409, 429);
      }
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.report WHERE assessment_id = ?::uuid", assessmentId))
        .isLessThanOrEqualTo(20);

    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("ALTER TABLE psc.report DISABLE TRIGGER USER");
      s.execute(
          "UPDATE psc.report SET created_at = now() - interval '2 hours' WHERE assessment_id = '"
              + assessmentId
              + "'");
      s.execute(
          "INSERT INTO psc.report (id, tenant_id, assessment_id, version_id, report_type,"
              + " template_id, title, formats, label, content, content_sha256,"
              + " results_fingerprint, created_by, created_at) SELECT gen_random_uuid(), tenant_id,"
              + " assessment_id, version_id, report_type, template_id, title, formats, label,"
              + " content, content_sha256, results_fingerprint, created_by, created_at"
              + " FROM (SELECT * FROM psc.report WHERE assessment_id = '"
              + assessmentId
              + "' LIMIT 1) r, generate_series(1, 100)");
      s.execute("ALTER TABLE psc.report ENABLE TRIGGER USER");
    }
    assertThat(code(report(world.manager, assessmentId, "scope_assessment")))
        .isEqualTo("REPORT_UNCHANGED");
    applicable();
    make(world.manager, "scope_assessment");
  }

  // ---------- The database on its own ----------

  @Test
  void theDatabaseKeepsReportsAsTheyAre() {
    String id = make(world.manager, "scope_assessment");
    String where = " WHERE id = '" + id + "'";
    String approve =
        "UPDATE psc.report SET label = 'customer_reviewed', approved_at = now(), approved_by = '%s'";
    for (String sql :
        List.of(
            "UPDATE psc.report SET content = '{}'",
            "UPDATE psc.report SET label = 'formally_approved'",
            "DELETE FROM psc.report",
            approve.formatted(world.manager.userId()),
            approve.formatted(world.manager2.userId()))) {
      assertThatThrownBy(() -> asApp(world.manager.userId(), sql + where))
          .as(sql)
          .isInstanceOf(SQLException.class);
    }
    // Nobody sets the label without an approved review, not even who could have approved it.
    assertThat(ask(world.owner, id).statusCode()).isEqualTo(202);
    for (Actor somebody : List.of(world.manager2, world.owner)) {
      assertThatThrownBy(
              () -> asApp(somebody.userId(), approve.formatted(somebody.userId()) + where))
          .hasMessageContaining("psc:report_invalid");
    }
    // A review of a report belongs to a report of that version.
    assertThatThrownBy(() ->
            asApp(
                world.owner.userId(),
                "INSERT INTO psc.review_task (id, tenant_id, version_id, assessment_id,"
                    + " product_id, kind, subject_type, subject_ref, requested_by, status,"
                    + " due_at, expires_at) SELECT gen_random_uuid(), tenant_id, version_id,"
                    + " assessment_id, product_id, kind, subject_type, gen_random_uuid()::text,"
                    + " requested_by, 'open', due_at, expires_at FROM psc.review_task"
                    + " WHERE subject_ref = '"
                    + id
                    + "'"))
        .hasMessageContaining("psc:report_invalid");
    // Without a label, or with a label it was not given, no report is stored.
    for (String label : List.of("NULL", "'customer_reviewed'", "'ai_generated_draft'", "''")) {
      String insert =
          "INSERT INTO psc.report (id, tenant_id, assessment_id, version_id, report_type,"
              + " template_id, title, formats, label, content, content_sha256,"
              + " results_fingerprint, created_by) SELECT gen_random_uuid(), tenant_id,"
              + " assessment_id, version_id, report_type, template_id, title, formats, "
              + label
              + ", content, content_sha256, results_fingerprint, created_by FROM psc.report";
      assertThatThrownBy(() -> asApp(world.manager.userId(), insert + where))
          .isInstanceOf(SQLException.class);
    }
  }

  private void asApp(UUID userId, String sql) throws SQLException {
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SET LOCAL app.tenant_id = '" + world.tenant.id() + "'");
      s.execute("SET LOCAL app.user_id = '" + userId + "'");
      s.executeUpdate(sql);
      c.commit();
    }
  }
}
