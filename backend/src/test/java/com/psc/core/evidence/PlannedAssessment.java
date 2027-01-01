package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.scope;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Steps of an assessment up to its evidence plan, shared by the tests of what rests on it. */
final class PlannedAssessment {

  static final String REASON =
      "The component handles marketing content only and is outside the documented boundary.";

  private PlannedAssessment() {}

  static void toApplicability(AssessmentWorld world, String id) {
    move(world.manager, id, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND status = 'open' AND kind = 'profile_confirmation'",
            id);
    ok(decide(world.owner, profile, "approve"));
    move(world.manager, id, "scoping");
    for (JsonNode component :
        ok(world.manager.browser().get("/api/v1/assessments/" + id + "/profile"))
            .path("undecidedComponents")) {
      created(scope(world.manager, id, component.asString(), "in", "It stores the demo data"));
    }
    move(world.manager, id, "scope_review", "applicability");
  }

  static void toPlanning(AssessmentWorld world, String id) {
    toApplicability(world, id);
    for (JsonNode r : requirements(world, id)) {
      ok(
          propose(
              world.manager,
              id,
              r.path("requirementId").asString(),
              "applicability",
              "applicable",
              REASON));
    }
    move(world.manager, id, "planning");
  }

  static JsonNode requirements(AssessmentWorld world, String id) {
    return ok(world.manager.browser().get("/api/v1/assessments/" + id + "/requirements"))
        .path("items");
  }

  /** Approved by a second person, which cancels the entries of the plan. */
  static void notApplicable(AssessmentWorld world, String id, String requirement) {
    String review =
        ok(propose(world.manager, id, requirement, "applicability", "not_applicable", REASON))
            .path("reviewId")
            .asString();
    ok(decide(world.assessor, review, "approve"));
  }

  /** Closes the version: nothing about it changes any more (gate 20). */
  static void close(AssessmentWorld world, String id) {
    ok(
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + id + "/lifecycle-transitions",
                "{\"to\":\"cancelled\",\"rationale\":\"The product is not sold any more.\"}",
                Map.of("If-Match", AssessmentWorld.etag(world.manager, id))));
  }

  static void refused(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.body()).contains(code);
    OpenApiSchemas.assertValid("Problem", Json.read(response.body()));
  }

  /** One or more statements as the application role, as Core would bind them; rolled back. */
  static void asApp(AssessmentWorld world, Actor actor, String sql) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + world.tenant.id() + "'");
      c.createStatement().execute("SET LOCAL app.user_id = '" + actor.userId() + "'");
      c.createStatement().execute(sql);
      // What is otherwise checked at commit.
      c.createStatement().execute("SET CONSTRAINTS ALL IMMEDIATE");
      c.rollback();
    }
  }

  static long seenBy(UUID tenant, String table) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + tenant + "'");
      try (var rs = c.createStatement().executeQuery("SELECT count(*) FROM psc." + table)) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  static String versionId(String id) {
    return Fixtures.text(
        "SELECT v.id::text FROM psc.assessment_version v JOIN psc.assessment a"
            + " ON a.id = v.assessment_id AND a.current_version_no = v.version_no"
            + " WHERE a.id = ?::uuid",
        id);
  }

  /** As an administrator of the database, past every trigger. */
  static void past(String sql) {
    try (Connection c = Fixtures.superuser()) {
      c.createStatement().execute("SET session_replication_role = replica");
      c.createStatement().execute(sql);
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  static void noCardDataStored(AssessmentWorld world, String... tables) {
    for (String table : tables) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc."
                      + table
                      + " t WHERE tenant_id = ? AND to_jsonb(t)::text ~ '4111.?1111'",
                  world.tenant.id()))
          .as(table)
          .isZero();
    }
  }
}
