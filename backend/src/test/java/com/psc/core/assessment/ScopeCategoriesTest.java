package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.category;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.report;
import static com.psc.core.support.AssessmentWorld.scope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.ReleaseGate;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * FR-SCOPE-04 (backlog item A1): the kinds of components come from the pack version an assessment
 * is pinned to, and from nowhere else. Synthetic packs only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class ScopeCategoriesTest extends IntegrationTest {

  private static final String REASON =
      "The component handles marketing content only and is outside the documented boundary.";
  private static final String OPERATOR = "email:ops.alice@ops.example.test";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String id;

  private void world(String pack, Consumer<ObjectNode> contents) throws Exception {
    world =
        new AssessmentWorld(
            port,
            artifacts,
            pack,
            p -> manifest("sds-1".equals(pack) ? PackFixtures.firstChapter(p) : p, contents));
    id = scoping(world);
  }

  private static PackContent manifest(PackContent pack, Consumer<ObjectNode> contents) {
    return PackFixtures.edit(
        pack,
        "manifest.json",
        m -> {
          contents.accept((ObjectNode) m.path("contents"));
          return m;
        });
  }

  /** As the first sample pack declared them up to version 0.7.0. */
  private static void earlier(ObjectNode contents) {
    var categories = (tools.jackson.databind.node.ArrayNode) contents.path("scopeCategories");
    categories.remove(2);
    ((ObjectNode) categories.get(0)).remove("defaultFor");
  }

  private static String scoping(AssessmentWorld world) {
    String id = world.createAssessment(world.manager);
    move(world.manager, id, "discovery", "profile_confirmation");
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            id);
    decide(world.owner, review, "approve");
    move(world.manager, id, "scoping");
    return id;
  }

  private JsonNode categories() {
    JsonNode all = ok(world.manager.browser().get(path("/scope-categories")));
    OpenApiSchemas.assertValidResponse("listScopeCategories", "200", all);
    return all;
  }

  private JsonNode decisions() {
    JsonNode all = ok(world.manager.browser().get(path("/scope-decisions")));
    OpenApiSchemas.assertValidResponse("listScopeDecisions", "200", all);
    return all;
  }

  private String path(String rest) {
    return "/api/v1/assessments/" + id + rest;
  }

  private void refused(String category, String decision, String code) {
    long before = rows();
    HttpResponse<String> answer =
        scope(world.manager, id, "refused-part", category, decision, REASON);
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(422);
    assertThat(Json.read(answer.body()).path("code").asString()).isEqualTo(code);
    assertThat(rows()).isEqualTo(before);
    assertThat(audited("denied", "refused-part").path("reasons").asString()).isEqualTo(code);
  }

  private long rows() {
    return Fixtures.count(
        "SELECT (SELECT count(*) FROM psc.scope_decision WHERE tenant_id = ?)"
            + " + (SELECT count(*) FROM psc.review_task WHERE tenant_id = ?)",
        world.tenant.id(),
        world.tenant.id());
  }

  private JsonNode audited(String outcome, String component) {
    return Json.read(
        Fixtures.text(
            "SELECT details::text FROM psc.audit_event WHERE tenant_id = ?"
                + " AND action = 'proposeScopeDecision' AND outcome = ?"
                + " AND details->>'componentRef' = ? ORDER BY occurred_at DESC LIMIT 1",
            world.tenant.id(),
            outcome,
            component));
  }

  private JsonNode reviewed(String review) {
    JsonNode detail = ok(world.assessor.browser().get("/api/v1/reviews/" + review));
    OpenApiSchemas.assertValidResponse("getReview", "200", detail);
    return detail;
  }

  private static String detail(JsonNode review, String name) {
    return review
        .path("details")
        .valueStream()
        .filter(d -> name.equals(d.path("name").asString()))
        .map(d -> d.path("value").asString())
        .findFirst()
        .orElse(null);
  }

  /** The row of a component in a new report about the scope. */
  private JsonNode reported(String component) {
    String made =
        created(report(world.manager, id, "scope_assessment")).path("reportId").asString();
    return row(content(made), component);
  }

  private String content(String reportId) {
    return ok(world.manager.browser().get("/api/v1/reports/" + reportId)).toString();
  }

  private static JsonNode row(String report, String component) {
    for (JsonNode section : Json.read(report).path("content").path("sections")) {
      for (JsonNode row : section.path("table").path("rows")) {
        if (row.get(0).asString().equals(component)) {
          return row;
        }
      }
    }
    throw new AssertionError(component + " is not in " + report);
  }

  // ---------- From the pack ----------

  @Test
  void eachStandardOffersAndStoresItsOwnCategories() throws Exception {
    world("sds-2", c -> {});
    assertThat(categories().findValuesAsString("categoryId"))
        .containsExactly("administered", "supporting", "elsewhere");
    refused("core", "in", "SCOPE_CATEGORY_UNKNOWN");
    JsonNode second =
        created(scope(world.manager, id, "admin-host", "supporting", "in", "It helps."));
    assertThat(second.path("categoryLabel").asString()).isEqualTo("Supporting system");

    world("sds-1", c -> {});
    assertThat(categories())
        .isEqualTo(
            Json.read(
                """
                [{"categoryId":"core","label":"Core system","decision":"in"},
                 {"categoryId":"investigate","label":"Needs investigation","decision":"in"},
                 {"categoryId":"outside","label":"Outside the demo service","decision":"out"}]
                """));
    refused("supporting", "in", "SCOPE_CATEGORY_UNKNOWN");
    created(scope(world.manager, id, "shop", "core", "in", "It takes orders."));
    JsonNode out = created(scope(world.manager, id, "wiki", "outside", "out", REASON));
    OpenApiSchemas.assertValid("ScopeDecision", out);
    assertThat(out.path("approvalState").asString()).isEqualTo("pending");
    assertThat(decisions().findValuesAsString("categoryLabel"))
        .containsExactly("Core system", "Outside the demo service");
    assertThat(audited("success", "wiki").path("category").asString()).isEqualTo("outside");
    assertThat(detail(reviewed(out.path("reviewId").asString()), "category"))
        .isEqualTo("Outside the demo service");
    assertThat(reported("shop").get(1).asString()).isEqualTo("Core system");
  }

  @Test
  void whatDoesNotFitIsRefusedAndNothingIsStored() throws Exception {
    world("sds-1", c -> {});
    for (String old :
        new String[] {
          "cde", "connected_to", "security_impacting", "out_of_scope_candidate", "other"
        }) {
      refused(old, "in", "SCOPE_CATEGORY_UNKNOWN");
      refused(old, "out", "SCOPE_CATEGORY_UNKNOWN");
    }
    refused(null, "in", "SCOPE_CATEGORY_REQUIRED");
    refused(null, "out", "SCOPE_CATEGORY_REQUIRED");
    refused("core", "out", "SCOPE_CATEGORY_DECISION");
    refused("outside", "in", "SCOPE_CATEGORY_DECISION");
    // Still to be investigated: that never excludes a component, whatever the reason says.
    refused("investigate", "out", "SCOPE_CATEGORY_DECISION");
    assertThat(scope(world.manager, id, "x", "no spaces", "in", REASON).statusCode())
        .isEqualTo(400);
    // The guard against exclusions by encryption alone comes first and is unchanged.
    HttpResponse<String> encrypted =
        scope(world.manager, id, "x", "outside", "out", "All data is encrypted.");
    assertThat(encrypted.statusCode()).isEqualTo(422);
    assertThat(encrypted.body()).contains("GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY");
  }

  @Test
  void aCategoryThatLooksLikeACardNumberIsNotStored() throws Exception {
    String card = "41111111" + "11111111";
    world("sds-1", c -> ((ObjectNode) c.path("scopeCategories").get(0)).put("categoryId", card));
    long before = rows();
    HttpResponse<String> answer = scope(world.manager, id, "shop", card, "in", "It takes orders.");
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(422);
    assertThat(answer.body()).contains("TEXT_PROHIBITED_DATA").doesNotContain(card);
    assertThat(rows()).isEqualTo(before);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ?"
                    + " AND details::text LIKE ?",
                world.tenant.id(),
                "%" + card + "%"))
        .isZero();
  }

  @Test
  void aPackWithoutCategoriesNeedsAndTakesNone() throws Exception {
    world("sds-1", c -> c.remove("scopeCategories"));
    assertThat(categories()).isEmpty();
    refused("core", "in", "SCOPE_CATEGORY_UNKNOWN");
    JsonNode in = created(scope(world.manager, id, "shop", null, "in", "It takes orders."));
    OpenApiSchemas.assertValid("ScopeDecision", in);
    assertThat(in.path("category").isNull() && in.path("categoryLabel").isNull()).isTrue();
    JsonNode out = created(scope(world.manager, id, "wiki", null, "out", REASON));
    assertThat(decisions()).hasSize(2);
    assertThat(audited("success", "wiki").has("category")).isFalse();
    // The exclusion waits for a second person all the same.
    String review = out.path("reviewId").asString();
    assertThat(detail(reviewed(review), "category")).isNull();
    assertThat(decide(world.manager, review, "approve").statusCode()).isIn(403, 404);
    assertThat(reported("wiki").get(1).asString()).isEqualTo("Not stated");
    assertThat(reported("wiki").get(3).asString()).isEqualTo("Waiting for approval");
    move(world.manager, id, "scope_review");
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(200);
    // Superseding a decision without a category works too.
    created(scope(world.manager, id, "shop", null, "in", "It takes orders and payments."));
  }

  @Test
  void anEarlierPackVersionStaysUsable() throws Exception {
    world("sds-1", ScopeCategoriesTest::earlier);
    assertThat(categories().findValuesAsString("categoryId"))
        .containsExactly("core", "investigate");
    created(scope(world.manager, id, "shop", "investigate", "in", "Not clear yet."));
    // It has no category for an exclusion: a person excludes without one, never with another.
    refused("investigate", "out", "SCOPE_CATEGORY_DECISION");
    refused("outside", "out", "SCOPE_CATEGORY_UNKNOWN");
    JsonNode out = created(scope(world.manager, id, "wiki", null, "out", REASON));
    assertThat(out.path("approvalState").asString()).isEqualTo("pending");
  }

  @Test
  void anOpenAssessmentKeepsTheCategoriesOfItsVersion() throws Exception {
    world("sds-1", ScopeCategoriesTest::earlier);
    PackContent newer =
        PackFixtures.withVersion(
            manifest(
                world.pack,
                c ->
                    ((ObjectNode) c.path("scopeCategories").get(0))
                        .put("categoryId", "renamed")
                        .put("defaultFor", "in")),
            "0.9.0");
    world.operator.install(newer.packId(), "0.9.0", world.packs.stage(newer), OPERATOR);
    assertThat(categories().findValuesAsString("categoryId"))
        .containsExactly("core", "investigate");
    refused("renamed", "in", "SCOPE_CATEGORY_UNKNOWN");
    created(scope(world.manager, id, "shop", "core", "in", "It takes orders."));
    id = scoping(world);
    assertThat(categories().findValuesAsString("categoryId"))
        .containsExactly("renamed", "investigate");
  }

  // ---------- History ----------

  /** A decision as it was stored before V41, which leaves such rows as they are. */
  private void earlierDecision(String component, String category, String decision)
      throws Exception {
    Fixtures.exec(
        "INSERT INTO psc.scope_decision (id, tenant_id, version_id, component_ref, category,"
            + " decision, justification, approval_state, proposed_by) SELECT ?, v.tenant_id, v.id,"
            + " ?, ?, ?, 'Written earlier', ?, ? FROM psc.assessment_version v"
            + " WHERE v.assessment_id = ?::uuid",
        UUID.randomUUID(),
        component,
        category,
        decision,
        "in".equals(decision) ? "not_required" : "accepted",
        world.manager.userId(),
        id);
  }

  @Test
  void earlierDecisionsKeepTheirValuesWordsAndApproval() throws Exception {
    world("sds-1", ScopeCategoriesTest::earlier);
    earlierDecision("a-vault", "cde", "in");
    earlierDecision("b-proxy", "connected_to", "in");
    earlierDecision("c-guard", "security_impacting", "in");
    earlierDecision("d-site", "out_of_scope_candidate", "out");
    earlierDecision("e-thing", "other", "in");
    JsonNode all = decisions();
    assertThat(all.findValuesAsString("category"))
        .containsExactly(
            "cde", "connected_to", "security_impacting", "out_of_scope_candidate", "other");
    assertThat(all.findValuesAsString("categoryLabel"))
        .containsExactly(
            "Cardholder data environment",
            "Connected to it",
            "Affects its security",
            "Probably out of scope",
            "Other");
    assertThat(all.get(3).path("approvalState").asString()).isEqualTo("accepted");
    assertThat(reported("a-vault").get(1).asString()).isEqualTo("Cardholder data environment");
    assertThat(reported("d-site").get(3).asString()).isEqualTo("Approved");
    // Deciding again needs a category of the pack; the earlier decision stays in the history.
    refused("cde", "in", "SCOPE_CATEGORY_UNKNOWN");
    created(scope(world.manager, id, "a-vault", "core", "in", "It stores the data."));
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.scope_decision WHERE tenant_id = ?"
                    + " AND category = 'cde' AND approval_state = 'superseded'",
                world.tenant.id()))
        .isEqualTo(1);
  }

  /** The pack uses one of the five earlier identifiers for something else. */
  @Test
  void anEarlierDecisionKeepsItsWordWhenThePackHasTheSameIdentifier() throws Exception {
    world(
        "sds-1",
        c -> {
          ObjectNode core = (ObjectNode) c.path("scopeCategories").get(0);
          core.put("categoryId", "other").putObject("label").put("en", "Of the pack");
        });
    earlierDecision("a-old", "other", "in");
    created(scope(world.manager, id, "b-new", "other", "in", "It takes orders."));
    assertThat(decisions().findValuesAsString("categoryLabel"))
        .containsExactly("Other", "Of the pack");
    assertThat(reported("a-old").get(1).asString()).isEqualTo("Other");
    assertThat(reported("b-new").get(1).asString()).isEqualTo("Of the pack");
  }

  @Test
  void aFinishedReportDoesNotChangeWithALaterDecision() throws Exception {
    world("sds-1", c -> {});
    earlierDecision("a-vault", "cde", "in");
    String made =
        created(report(world.manager, id, "scope_assessment")).path("reportId").asString();
    String hash = "SELECT content_sha256 FROM psc.report WHERE id = ?::uuid";
    String before = Fixtures.text(hash, made);
    created(scope(world.manager, id, "a-vault", "core", "in", "It stores the data."));
    assertThat(row(content(made), "a-vault").get(1).asString())
        .isEqualTo("Cardholder data environment");
    assertThat(Fixtures.text(hash, made)).isEqualTo(before);
  }

  @Test
  void theDatabaseNeverLetsACategoryChange() throws Exception {
    world("sds-1", c -> c.remove("scopeCategories"));
    created(scope(world.manager, id, "shop", null, "in", "It takes orders."));
    earlierDecision("a-vault", "cde", "in");
    for (String change :
        new String[] {
          "SET category = 'core' WHERE component_ref = 'shop'",
          "SET category = NULL WHERE component_ref = 'a-vault'",
          "SET category = 'core' WHERE component_ref = 'a-vault'",
          "SET category_of_pack = true WHERE component_ref = 'a-vault'"
        }) {
      assertThatThrownBy(() -> asAdmin("UPDATE psc.scope_decision " + change))
          .as(change)
          .hasMessageContaining("scope_decision_immutable");
    }
    // Without the mark of a pack only the five earlier values are possible, as before V41.
    assertThatThrownBy(() -> earlierDecision("b", "core", "in"))
        .hasMessageContaining("scope_decision_category_check");
    assertThatThrownBy(() -> earlierDecision("b", null, "in"))
        .hasMessageContaining("scope_decision_category_check");
    // What the rollback guide asks for: decisions an earlier program cannot report correctly.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.scope_decision WHERE category_of_pack"
                    + " AND tenant_id = ?",
                world.tenant.id()))
        .isEqualTo(1);
    // The platform's own role would see no company and count 0; the guide's first line prevents it.
    try (Connection c = Fixtures.asOwner();
        var s = c.createStatement()) {
      s.execute("SET row_security = off");
      assertThatThrownBy(() ->
              s.executeQuery("SELECT count(*) FROM psc.scope_decision WHERE category_of_pack"))
          .hasMessageContaining("row-level security");
    }
  }

  private void asAdmin(String update) throws Exception {
    try (Connection c = Fixtures.superuser();
        PreparedStatement s =
            c.prepareStatement(update + " AND tenant_id = '" + world.tenant.id() + "'")) {
      s.executeUpdate();
    }
  }

  // ---------- Access ----------

  @Test
  void anotherCompanyAndAnotherProductSeeNoCategories() throws Exception {
    world("sds-1", c -> {});
    String mine = path("/scope-categories");
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-2");
    assertThat(other.manager.browser().get(mine).statusCode()).isEqualTo(404);
    assertThat(scope(other.manager, id, "shop", "core", "in", "It takes orders.").statusCode())
        .isEqualTo(404);
    var elsewhere = world.actor("product_owner");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    assertThat(elsewhere.browser().get(mine).statusCode()).isEqualTo(404);
    var auditor = world.actor("readonly_auditor");
    assertThat(auditor.browser().get(mine).statusCode()).isEqualTo(200);
    assertThat(category(auditor, id, "out")).isEqualTo("outside");
    assertThat(scope(auditor, id, "shop", "core", "in", "It takes orders.").statusCode())
        .isEqualTo(403);
  }

  @Test
  void aPackThatFailsItsCheckShowsDecisionsButTakesNone() throws Exception {
    world("sds-1", c -> {});
    created(scope(world.manager, id, "shop", "core", "in", "It takes orders."));
    Fixtures.exec("ALTER TABLE psc.pack_version DISABLE TRIGGER USER");
    try {
      Fixtures.exec(
          "UPDATE psc.pack_version SET bundle_sha256 = repeat(md5(pack_id), 2) WHERE pack_id = ?",
          world.packId);
    } finally {
      Fixtures.exec("ALTER TABLE psc.pack_version ENABLE TRIGGER USER");
    }
    // Its words cannot be trusted any more, so the identifier stands for them.
    assertThat(decisions().get(0).path("categoryLabel").asString()).isEqualTo("core");
    assertThat(world.manager.browser().get(path("/scope-categories")).statusCode()).isEqualTo(409);
    assertThat(scope(world.manager, id, "wiki", "core", "in", "It takes orders.").statusCode())
        .isEqualTo(409);
  }
}
