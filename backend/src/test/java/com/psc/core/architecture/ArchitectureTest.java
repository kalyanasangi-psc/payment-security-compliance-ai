package com.psc.core.architecture;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.architecture.internal.Model;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The model of an environment (FR-ARCH-01 to 03, 05, 06). Synthetic data only. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class ArchitectureTest extends IntegrationTest {

  private static final JsonMapper JSON = JsonMapper.shared();

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
  }

  /** Shop, payment page and card store; card numbers flow through all three. */
  private static ObjectNode shop() {
    return (ObjectNode)
        Json.read(
            """
            {"basedOn":null,
             "elements":[
               {"elementId":"c-1","type":"application","name":"Web shop","componentVersion":"2.1"},
               {"elementId":"c-2","type":"service","name":"Payment page"},
               {"elementId":"c-3","type":"database","name":"Card store"}],
             "relationships":[
               {"relationshipId":"r-1","from":"c-1","to":"c-2","type":"communicates_with"}],
             "dataFlows":[
               {"flowId":"f-1","kind":"payment","dataTypes":["token","pan"],
                "path":["c-1","c-2","c-3"]}],
             "trustBoundaries":[
               {"boundaryId":"b-1","name":"Card zone","members":["c-3","c-2"]}]}
            """);
  }

  private String versions() {
    return "/api/v1/environments/" + world.environmentId + "/architecture-versions";
  }

  private static String one(String id) {
    return "/api/v1/architecture-versions/" + id;
  }

  private HttpResponse<String> save(Actor by, JsonNode body) {
    return by.browser().post(versions(), body.toString());
  }

  private String saved(Actor by, JsonNode body) {
    JsonNode version = created(save(by, body));
    OpenApiSchemas.assertValid("ArchitectureVersionSummary", version);
    return version.path("architectureVersionId").asString();
  }

  private HttpResponse<String> decide(Actor by, String id, String body) {
    return world.decideArchitecture(by, id, body);
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  private JsonNode read(Actor by, String id) {
    JsonNode model = ok(by.browser().get(one(id)));
    OpenApiSchemas.assertValidResponse("getArchitectureVersion", "200", model);
    return model;
  }

  private static ObjectNode part(ObjectNode body, String list, int index) {
    return (ObjectNode) body.path(list).get(index);
  }

  private static ObjectNode basedOn(ObjectNode body, String id) {
    return body.put("basedOn", id);
  }

  @Test
  void everyKindOfPartIsStoredWithItsSource() {
    ObjectNode body = shop();
    int next = 10;
    for (String type : new java.util.TreeSet<>(Model.ELEMENT_TYPES)) {
      ((ArrayNode) body.path("elements"))
          .addObject()
          .put("elementId", "c-" + next++)
          .put("type", type)
          .put("name", "Example " + type);
    }
    int from = 10;
    for (String type : new java.util.TreeSet<>(Model.RELATIONSHIP_TYPES)) {
      ((ArrayNode) body.path("relationships"))
          .addObject()
          .put("relationshipId", "r-" + next++)
          .put("from", "c-" + from++)
          .put("to", "c-1")
          .put("type", type);
    }
    ObjectNode flow =
        ((ArrayNode) body.path("dataFlows"))
            .addObject()
            .put("flowId", "f-2")
            .put("kind", "sensitive");
    Model.DATA_TYPES.forEach(flow.putArray("dataTypes")::add);
    flow.putArray("path").add("c-3").add("c-1").add("c-3");

    JsonNode model = read(world.owner, saved(world.manager, body));
    assertThat(model.path("elements")).hasSize(19);
    assertThat(model.path("relationships")).hasSize(8);
    assertThat(model.path("dataFlows")).hasSize(2);
    assertThat(model.path("trustBoundaries")).hasSize(1);
    String me = world.manager.userId().toString();
    for (String list : List.of("elements", "relationships", "dataFlows", "trustBoundaries")) {
      for (JsonNode part : model.path(list)) {
        JsonNode fact = part.path("facts").get(0);
        assertThat(fact.path("label").asString()).isEqualTo("customer_declaration");
        assertThat(fact.path("sources").get(0).path("ref").asString()).as(list).isEqualTo(me);
      }
    }
    // The contract names exactly the kinds the program knows.
    JsonNode types =
        OpenApiSchemas.root()
            .at(
                "/components/schemas/NewArchitectureVersion/properties/elements/items/properties/type/enum");
    assertThat(types.valueStream().map(JsonNode::asString))
        .containsExactlyInAnyOrderElementsOf(Model.ELEMENT_TYPES);
  }

  @Test
  void anEditMakesANewVersionAndKeepsTheOldOne() {
    String first = saved(world.manager, shop());
    final JsonNode before = read(world.manager, first);
    ObjectNode changed = basedOn(shop(), first);
    part(changed, "elements", 2).put("name", "Card vault");
    part(changed, "dataFlows", 0).putArray("dataTypes").add("pan").add("token"); // other order
    String second = saved(world.owner, changed);

    assertThat(read(world.manager, first)).isEqualTo(before);
    JsonNode after = read(world.manager, second);
    assertThat(after.path("versionNo").asInt()).isEqualTo(2);
    assertThat(after.path("previousVersionId").asString()).isEqualTo(first);
    // Who changed a part answers for it; the rest keeps its source.
    for (JsonNode e : after.path("elements")) {
      assertThat(e.path("facts").get(0).path("sources").get(0).path("ref").asString())
          .as(e.path("name").asString())
          .isEqualTo(
              ("Card vault".equals(e.path("name").asString()) ? world.owner : world.manager)
                  .userId()
                  .toString());
    }
    JsonNode list = ok(world.assessor.browser().get(versions()));
    OpenApiSchemas.assertValidResponse("listArchitectureVersions", "200", list);
    assertThat(list.valueStream().map(v -> v.path("versionNo").asInt())).containsExactly(2, 1);

    // Nothing new, and working on an older version, which would undo what others did.
    assertThat(code(save(world.manager, basedOn(changed, second))))
        .isEqualTo("ARCHITECTURE_UNCHANGED");
    part(changed, "elements", 0).put("name", "Shop");
    for (String old : new String[] {first, null, UUID.randomUUID().toString()}) {
      HttpResponse<String> late = save(world.manager, basedOn(changed, old));
      assertThat(late.statusCode()).isEqualTo(409);
      assertThat(code(late)).isEqualTo("ARCHITECTURE_OUTDATED");
    }
  }

  @Test
  void twoVersionsAreComparedPartByPart() {
    String first = saved(world.manager, shop());
    ObjectNode changed = basedOn(shop(), first);
    part(changed, "elements", 2).put("name", "Card vault");
    ((ArrayNode) changed.path("relationships")).removeAll();
    ((ArrayNode) changed.path("elements"))
        .addObject()
        .put("elementId", "c-4")
        .put("type", "hsm")
        .put("name", "Key box");
    String second = saved(world.manager, changed);

    JsonNode diff = ok(world.assessor.browser().get(one(second) + "/diff?against=" + first));
    OpenApiSchemas.assertValidResponse("diffArchitectureVersions", "200", diff);
    assertThat(
            diff.path("changes")
                .valueStream()
                .map(c -> c.path("change").asString() + " " + c.path("id").asString()))
        .containsExactlyInAnyOrder("changed c-3", "added c-4", "removed r-1");
    JsonNode renamed = diff.path("changes").get(0);
    assertThat(renamed.path("before").path("name").asString()).isEqualTo("Card store");
    assertThat(renamed.path("after").path("name").asString()).isEqualTo("Card vault");
    // Also the two components of the connection that is gone.
    assertThat(diff.path("affectedComponents").valueStream().map(JsonNode::asString))
        .containsExactly("Card store", "Card vault", "Key box", "Payment page", "Web shop");
    assertThat(
            ok(world.manager.browser().get(one(first) + "/diff?against=" + first)).path("changes"))
        .isEmpty();
  }

  @Test
  void onlyTheNewestVersionIsConfirmedAndOnlyOnce() {
    String first = saved(world.manager, shop());
    assertThat(read(world.manager, first).has("confirmation")).isFalse();
    for (Actor other : List.of(world.assessor, world.admin)) {
      assertThat(decide(other, first, "{\"decision\":\"confirm\"}").statusCode()).isEqualTo(403);
    }
    assertThat(decide(world.owner, first, "{\"decision\":\"reject\"}").statusCode()).isEqualTo(400);
    JsonNode rejected =
        ok(
            decide(
                world.owner,
                first,
                "{\"decision\":\"reject\",\"corrections\":\"One is missing\"}"));
    OpenApiSchemas.assertValidResponse("confirmProfile", "200", rejected);
    assertThat(code(decide(world.owner, first, "{\"decision\":\"confirm\"}")))
        .isEqualTo("ARCHITECTURE_DECIDED");

    ObjectNode changed = basedOn(shop(), first);
    part(changed, "elements", 0).put("componentVersion", "2.2");
    String second = saved(world.manager, changed);
    ok(decide(world.owner, second, "{\"decision\":\"confirm\"}"));
    JsonNode confirmed = read(world.manager, second).path("confirmation");
    assertThat(confirmed.path("confirmedBy").asString()).isEqualTo(world.owner.userId().toString());
    JsonNode list = ok(world.manager.browser().get(versions()));
    assertThat(list.get(0).path("confirmed").asBoolean()).isTrue();
    assertThat(list.get(1).path("confirmed").asBoolean()).isFalse();
    assertThat(list.get(1).path("decision").path("corrections").asString())
        .isEqualTo("One is missing");

    part(changed, "elements", 0).put("componentVersion", "2.3");
    String third = saved(world.manager, basedOn(changed, second));
    part(changed, "elements", 0).put("componentVersion", "2.4");
    saved(world.manager, basedOn(changed, third));
    assertThat(code(decide(world.owner, third, "{\"decision\":\"confirm\"}")))
        .isEqualTo("ARCHITECTURE_OUTDATED");
  }

  @Test
  void aDecisionNamesTheVersionThatWasShown() {
    String id = saved(world.manager, shop());
    String confirm = "{\"decision\":\"confirm\"}";
    String path = one(id) + "/confirmation";
    assertThat(world.owner.browser().post(path, confirm).statusCode()).isEqualTo(400);
    for (String other : List.of("\"av-999-open\"", "\"av-1-decided\"", "*")) {
      var refused = world.owner.browser().post(path, confirm, Map.of("If-Match", other));
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(412);
      assertThat(code(refused)).isEqualTo("PRECONDITION_FAILED");
    }
    assertThat(read(world.manager, id).has("confirmation")).isFalse();
    ok(decide(world.owner, id, confirm));
  }

  @Test
  void partsThatDoNotFitTogetherAreRefused() {
    List<java.util.function.Consumer<ObjectNode>> faults =
        List.of(
            b -> ((ArrayNode) b.path("elements")).removeAll(),
            b -> part(b, "elements", 1).put("elementId", "c-1"),
            b -> part(b, "elements", 1).put("name", "WEB SHOP"),
            b -> part(b, "elements", 1).put("name", "<b>Shop</b>"),
            b -> part(b, "elements", 1).put("name", "arn:aws:iam::1:role"),
            b -> part(b, "elements", 1).put("type", "spaceship"),
            b -> part(b, "elements", 1).putNull("type"),
            b -> part(b, "elements", 1).put("label", "verified_fact"),
            b -> part(b, "elements", 1).putArray("facts"),
            b -> part(b, "relationships", 0).put("to", "c-9"),
            b -> part(b, "relationships", 0).put("to", "c-1"),
            b -> part(b, "relationships", 0).put("relationshipId", "c-1"),
            b -> part(b, "dataFlows", 0).putArray("path").add("c-1"),
            b -> part(b, "dataFlows", 0).putArray("path").add("c-1").add("c-1"),
            b -> part(b, "dataFlows", 0).putArray("path").add("c-1").add("c-9"),
            b -> part(b, "dataFlows", 0).putArray("path").add("c-1").addNull(),
            b -> part(b, "dataFlows", 0).putArray("dataTypes"),
            b -> part(b, "dataFlows", 0).putArray("dataTypes").add("pan").add("pan"),
            b -> part(b, "dataFlows", 0).putArray("dataTypes").add("4111"),
            b -> part(b, "trustBoundaries", 0).putArray("members").add("c-9"),
            b -> part(b, "trustBoundaries", 0).putArray("members").add("c-1").add("c-1"),
            b -> b.remove("elements"),
            b -> b.put("confirmed", true));
    for (int i = 0; i < faults.size(); i++) {
      ObjectNode body = shop();
      faults.get(i).accept(body);
      HttpResponse<String> response = save(world.manager, body);
      assertThat(response.statusCode()).as(i + " " + response.body()).isEqualTo(400);
    }
    ObjectNode many = shop();
    for (int i = 0; i < 500; i++) {
      ((ArrayNode) many.path("elements"))
          .addObject()
          .put("elementId", "x-" + i)
          .put("type", "service")
          .put("name", "S" + i);
    }
    assertThat(save(world.manager, many).statusCode()).isEqualTo(400);
    assertThat(ok(world.manager.browser().get(versions()))).isEmpty();
  }

  @Test
  void textWithProhibitedDataIsRefusedAndNotStored() {
    String card = "4111 1111 1111 1111";
    List<java.util.function.Consumer<ObjectNode>> places =
        List.of(
            b -> part(b, "elements", 0).put("name", card),
            b -> part(b, "elements", 0).put("componentVersion", card),
            b -> part(b, "trustBoundaries", 0).put("name", card),
            b -> part(b, "elements", 0).put("name", "4111:1111:1111:1111"),
            // Spread over two names, with a version between them, or next to each other in the list
            // that people see.
            b -> {
              part(b, "elements", 0).put("name", "4111 1111");
              part(b, "elements", 1).put("name", "1111 1111");
            },
            b -> {
              part(b, "elements", 0).put("name", "4111:1111");
              part(b, "elements", 1).put("name", "1111:1111");
            },
            b -> {
              part(b, "elements", 0).put("name", "4242 4242");
              part(b, "elements", 2).put("name", "4242 42 42");
            });
    for (int i = 0; i < places.size(); i++) {
      ObjectNode body = shop();
      places.get(i).accept(body);
      HttpResponse<String> response = save(world.manager, body);
      assertThat(response.statusCode()).as(i + " " + response.body()).isEqualTo(422);
      assertThat(response.body()).doesNotContain("1111");
    }
    assertThat(ok(world.manager.browser().get(versions()))).isEmpty();
    // Network addresses with ports are no pieces of a number.
    ObjectNode addresses = shop();
    for (int i = 0; i < 3; i++) {
      part(addresses, "elements", i).put("name", "10.20.30.4" + i + ":8443");
    }
    String id = saved(world.manager, addresses);
    ObjectNode reject =
        JSON.createObjectNode().put("decision", "reject").put("corrections", "See " + card);
    HttpResponse<String> response = decide(world.owner, id, reject.toString());
    assertThat(response.statusCode()).isEqualTo(422);
    assertThat(response.body()).doesNotContain("1111");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.architecture_decision WHERE architecture_id = ?::uuid",
                id))
        .isZero();
  }

  @Test
  void nobodyOutsideTheProductOrTheCompanySeesIt() throws Exception {
    String id = saved(world.manager, shop());
    AssessmentWorld other = new AssessmentWorld(port, artifacts.resolve("other"), "sds-1");
    String theirs =
        created(
                other
                    .manager
                    .browser()
                    .post(
                        "/api/v1/environments/" + other.environmentId + "/architecture-versions",
                        shop().toString()))
            .path("architectureVersionId")
            .asString();
    Users.SignedIn scoped = Users.signIn(port, world.tenant, "compliance_manager", "product_owner");
    Fixtures.scopeToProducts(
        Fixtures.userId(world.tenant, scoped.subject()), UUID.randomUUID().toString());
    for (var stranger : List.of(other.manager.browser(), scoped.browser())) {
      assertThat(stranger.get(versions()).statusCode()).isEqualTo(404);
      assertThat(stranger.post(versions(), shop().toString()).statusCode()).isEqualTo(404);
      assertThat(stranger.get(one(id)).statusCode()).isEqualTo(404);
      assertThat(stranger.get(one(id) + "/diff?against=" + id).statusCode()).isEqualTo(404);
      assertThat(
              stranger
                  .post(
                      one(id) + "/confirmation",
                      "{\"decision\":\"confirm\"}",
                      Map.of("If-Match", "\"av-1-open\""))
                  .statusCode())
          .isEqualTo(404);
    }
    assertThat(world.manager.browser().get(one(id) + "/diff?against=" + theirs).statusCode())
        .isEqualTo(404);
    Users.SignedIn auditor = Users.signIn(port, world.tenant, "evidence_contributor");
    assertThat(auditor.browser().get(one(id)).statusCode()).isEqualTo(403);
  }

  /** The same rules hold for the program's own database user, without the program. */
  @Test
  void theDatabaseKeepsAVersionAsItWas() throws Exception {
    String id = saved(world.manager, shop());
    ok(decide(world.owner, id, "{\"decision\":\"confirm\"}"));
    String tenant = world.tenant.id().toString();
    String me = world.manager.userId().toString();
    String fact = fact(me);
    for (String table :
        List.of(
            "architecture_version",
            "architecture_component",
            "architecture_relationship",
            "architecture_flow",
            "architecture_boundary",
            "architecture_decision")) {
      refused(tenant, me, "DELETE FROM psc." + table, "permission denied");
      refused(
          tenant, me, "UPDATE psc." + table + " SET tenant_id = tenant_id", "permission denied");
      assertThatThrownBy(() ->
              Fixtures.exec("DELETE FROM psc." + table + " WHERE tenant_id = ?::uuid", tenant))
          .as(table)
          .hasStackTraceContaining("psc:append_only");
    }
    refused(
        tenant,
        me,
        "INSERT INTO psc.architecture_component (tenant_id, architecture_id, element_id, type, name,"
            + " facts) VALUES ('%s', '%s', 'c-9', 'api', 'Late', %s)".formatted(tenant, id, fact),
        "psc:architecture_complete");
    String version =
        "INSERT INTO psc.architecture_version (id, tenant_id, environment_id, version_no,"
            + " previous_id, created_by) VALUES ('%s', '%s', '%s', %d, %s, '%s')";
    String next = UUID.randomUUID().toString();
    String environment = world.environmentId;
    refused(
        tenant,
        me,
        version.formatted(next, tenant, environment, 3, "'" + id + "'", me),
        "psc:architecture_previous");
    refused(
        tenant,
        me,
        version.formatted(next, tenant, environment, 2, "'" + id + "'", world.owner.userId()),
        "psc:actor_mismatch");
    String good = version.formatted(next, tenant, environment, 2, "'" + id + "'", me);
    String component =
        ";INSERT INTO psc.architecture_component (tenant_id, architecture_id, element_id, type,"
            + " name, facts) VALUES ('%s', '%s', 'c-1', 'api', 'A', %s)";
    refused(
        tenant,
        me,
        good + component.formatted(tenant, next, fact(world.owner.userId().toString())),
        "psc:architecture_source");
    refused(
        tenant,
        me,
        good + component.formatted(tenant, next, fact.replace("customer_decl", "verified_f")),
        "psc:architecture_source");
    refused(
        tenant,
        me,
        good
            + component.formatted(tenant, next, fact)
            + ";INSERT INTO psc.architecture_boundary (tenant_id, architecture_id, boundary_id,"
            + " name, members, facts) VALUES ('%s', '%s', 'b-1', 'Z', ARRAY['c-1','c-2'], %s)"
                .formatted(tenant, next, fact),
        "psc:architecture_unknown_element");
    // Somebody of another company sees nothing of it, even without the program's checks.
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      bind(c, UUID.randomUUID().toString(), me);
      try (var rs =
          c.createStatement().executeQuery("SELECT count(*) FROM psc.architecture_component")) {
        rs.next();
        assertThat(rs.getLong(1)).isZero();
      }
      c.rollback();
    }
  }

  @Test
  void onlyTheNewestVersionIsDecidedInTheDatabaseToo() throws Exception {
    String first = saved(world.manager, shop());
    ObjectNode changed = basedOn(shop(), first);
    part(changed, "elements", 0).put("name", "Shop");
    saved(world.manager, changed);
    String owner = world.owner.userId().toString();
    refused(
        world.tenant.id().toString(),
        owner,
        "INSERT INTO psc.architecture_decision (tenant_id, architecture_id, decision, decided_by)"
            + " VALUES ('%s', '%s', 'confirm', '%s')".formatted(world.tenant.id(), first, owner),
        "psc:architecture_newer");
  }

  @Test
  void nobodyFillsAnEnvironmentWithVersions() {
    ObjectNode body = shop();
    String last = null;
    for (int i = 0; i < 100; i++) {
      part(body, "elements", 0).put("name", "Shop " + i);
      last = saved(world.manager, body.put("basedOn", last));
    }
    part(body, "elements", 0).put("name", "One more");
    HttpResponse<String> response = save(world.manager, basedOn(body, last));
    assertThat(response.statusCode()).isEqualTo(409);
    assertThat(code(response)).isEqualTo("TOO_MANY_VERSIONS");
  }

  private static String fact(String user) {
    return ("'[{\"key\":\"recorded\",\"value\":true,\"label\":\"customer_declaration\",\"sources\":"
            + "[{\"kind\":\"customer_confirmation\",\"ref\":\"%s\"}]}]'::jsonb")
        .formatted(user);
  }

  private static void bind(Connection c, String tenant, String user) throws Exception {
    c.createStatement()
        .execute(
            "SELECT set_config('app.tenant_id', '%s', true), set_config('app.user_id', '%s', true)"
                .formatted(tenant, user));
  }

  private static void refused(String tenant, String user, String sql, String reason)
      throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      bind(c, tenant, user);
      assertThatThrownBy(() -> c.createStatement().execute(sql))
          .as(sql)
          .hasMessageContaining(reason);
      c.rollback();
    }
  }
}
