package com.psc.core.transition;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.scope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Lifecycle and scope change only through the functions of V45, also for the program itself. */
class GuardedLifecycleTest extends IntegrationTest {

  private static final String MET = "'[{\"predicate\":\"p\",\"result\":\"met\"}]'";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessment;
  private String version;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessment = world.createAssessment(world.manager);
    version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessment);
  }

  /** As the program's database user, in the name of a person; rolled back afterwards. */
  private void refused(UUID user, String sql, String reason) throws Exception {
    try (Connection c = app(world.tenant.id().toString(), user)) {
      assertThatThrownBy(() -> c.createStatement().execute(sql))
          .as(sql)
          .hasMessageContaining(reason);
      c.rollback();
    }
  }

  private static Connection app(String tenant, UUID user) throws Exception {
    Connection c = Fixtures.asApp();
    c.setAutoCommit(false);
    c.createStatement()
        .execute(
            "SELECT set_config('app.tenant_id', '%s', true), set_config('app.user_id', '%s', true)"
                .formatted(tenant, user));
    return c;
  }

  private String step(String to, UUID actor, String conditions) {
    return "SELECT psc.apply_lifecycle_transition('%s', 1, '%s', '%s', NULL, %s)"
        .formatted(version, to, actor, conditions);
  }

  private String record(String decision, UUID actor, String review) {
    return ("SELECT psc.record_scope_decision('%s', '%s', 'shop', NULL, '%s', 'A good reason', '%s',"
            + " NULL, '[]', %s)")
        .formatted(UUID.randomUUID(), version, decision, actor, review);
  }

  @Test
  void theProgramAndTheDatabaseKnowTheSameSteps() throws Exception {
    List<String> states =
        Fixtures.text(
                "SELECT string_agg(m[1], ',') FROM pg_constraint c, regexp_matches("
                    + "pg_get_constraintdef(c.oid), '''([a-z_]+)''', 'g') m"
                    + " WHERE c.conname = 'assessment_version_lifecycle_state_check'")
            .transform(s -> List.of(s.split(",")));
    assertThat(states).hasSize(19).allMatch(Lifecycle::known);
    try (Connection c = Fixtures.asOwner();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT f, t, psc.lifecycle_edge(f, t) FROM unnest(ARRAY['"
                        + String.join("','", states)
                        + "']) f, unnest(ARRAY['"
                        + String.join("','", states)
                        + "']) t")) {
      int seen = 0;
      while (rs.next()) {
        String from = rs.getString(1);
        String to = rs.getString(2);
        boolean expected =
            Lifecycle.CANCELLED.equals(to)
                ? !Lifecycle.FINAL.contains(from)
                : Lifecycle.edge(from, to)
                    || Lifecycle.COMPLETED_FROM.equals(from) && Lifecycle.APPROVED.equals(to);
        assertThat(rs.getBoolean(3)).as(from + " -> " + to).isEqualTo(expected);
        seen++;
      }
      assertThat(seen).isEqualTo(19 * 19);
    }
  }

  @Test
  void theProgramCannotWriteTheStateItself() throws Exception {
    UUID me = world.manager.userId();
    for (String sql :
        List.of(
            "UPDATE psc.assessment_version SET lifecycle_state = 'scoping'",
            "UPDATE psc.assessment_version SET immutable_at = now(), closed_reason = 'completed'",
            "INSERT INTO psc.assessment_version (id, tenant_id, assessment_id, version_no,"
                + " lifecycle_state, rules_runtime_version, pins, created_by) SELECT"
                + " gen_random_uuid(), tenant_id, assessment_id, 2, 'final_review',"
                + " rules_runtime_version, pins, created_by FROM psc.assessment_version",
            "INSERT INTO psc.lifecycle_history (id) VALUES (gen_random_uuid())",
            "INSERT INTO psc.scope_decision (id) VALUES (gen_random_uuid())",
            "UPDATE psc.scope_decision SET approval_state = 'accepted'",
            "SELECT psc.lifecycle_edge('created', 'discovery')")) {
      refused(me, sql, "permission denied");
    }
    // The one column that locks need cannot change either.
    refused(
        me,
        "UPDATE psc.assessment_version SET id = gen_random_uuid()",
        "version_identity_immutable");
  }

  @Test
  void aStepNeedsAnEdgeItsConditionsAndThePersonWhoActs() throws Exception {
    UUID me = world.manager.userId();
    refused(me, step("collection", me, MET), "psc:lifecycle_edge");
    refused(me, step("approved_readiness", me, MET), "psc:lifecycle_edge");
    refused(me, step("discovery", world.owner.userId(), MET), "psc:actor_mismatch");
    for (String conditions :
        List.of(
            "'[]'",
            "'{}'",
            "NULL",
            "'[{\"predicate\":\"p\"}]'",
            "'[{\"result\":\"met\"},{\"result\":\"not_met\"}]'")) {
      refused(me, step("discovery", me, conditions), "psc:lifecycle_conditions");
    }
    refused(me, step("discovery", me, MET).replace(", 1,", ", 7,"), "psc:stale_row_version");
    refused(me, step("discovery", me, MET).replace(", 1,", ", NULL,"), "psc:stale_row_version");
    refused(
        me,
        "SELECT psc.supersede_assessment_version('" + version + "')",
        "psc:supersede_without_request");
    refused(me, record("in", me, "NULL"), "psc:lifecycle_state");
    // Another company does not find it.
    try (Connection c = app(UUID.randomUUID().toString(), me)) {
      assertThatThrownBy(() -> c.createStatement().execute(step("discovery", me, MET)))
          .hasMessageContaining("psc:not_found");
      c.rollback();
    }
    // The good case, so that the refusals above are for the reasons they name.
    try (Connection c = app(world.tenant.id().toString(), me)) {
      c.createStatement().execute(step("discovery", me, MET));
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT count(*) FROM psc.lifecycle_history WHERE version_id = '"
                      + version
                      + "' AND to_state = 'discovery'")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(1);
      }
      c.rollback();
    }
  }

  @Test
  void anExclusionNeedsAReviewAndASecondPerson() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid AND status = 'open'",
            version);
    assertThat(decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    move(world.manager, assessment, "scoping");
    UUID me = world.manager.userId();
    refused(me, record("out", me, "NULL"), "psc:scope_review_required");
    refused(me, record("out", me, "'" + profile + "'"), "psc:scope_review_required");
    refused(me, record("in", world.owner.userId(), "NULL"), "psc:actor_mismatch");

    JsonNode exclusion =
        created(
            scope(
                world.manager,
                assessment,
                "marketing-site",
                "out",
                "The component handles marketing content only and is outside the boundary."));
    String id = exclusion.path("scopeDecisionId").asString();
    String review = exclusion.path("reviewId").asString();
    String approve = "SELECT psc.decide_scope_decision('%s', '%s', true)";
    refused(me, approve.formatted(id, review), "psc:sod_violation");
    // Nobody has decided the review yet.
    refused(world.assessor.userId(), approve.formatted(id, review), "psc:scope_review_required");
    refused(world.assessor.userId(), approve.formatted(id, profile), "psc:not_found");
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.text("SELECT approval_state FROM psc.scope_decision WHERE id = ?::uuid", id))
        .isEqualTo("accepted");
  }

  @Test
  void nobodyWritesADecidedReview() throws Exception {
    UUID me = world.manager.userId();
    String task =
        "INSERT INTO psc.review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
            + " subject_type, subject_ref, payload, due_at, expires_at, status, decision,"
            + " decided_by, decided_at) SELECT gen_random_uuid(), v.tenant_id, v.id,"
            + " v.assessment_id, a.product_id, 'migration_approval', 'assessment_version',"
            + " v.id::text, '{}', now(), now(), %s FROM psc.assessment_version v JOIN"
            + " psc.assessment a ON a.id = v.assessment_id WHERE v.id = '"
            + version
            + "'";
    refused(
        me, task.formatted("'decided', 'approve', '" + me + "', now()"), "psc:review_starts_open");
    move(world.manager, assessment, "discovery", "profile_confirmation");
    refused(
        me,
        "UPDATE psc.review_task SET status = 'decided', decision = 'approve', decided_at = now(),"
            + " decided_by = '"
            + world.owner.userId()
            + "'",
        "psc:actor_mismatch");
  }

  /** Two people decide on one component at once: no review stays open that nobody can close. */
  @Test
  void decisionsAtTheSameTimeLeaveOneOpenReview() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid AND status = 'open'",
            version);
    assertThat(decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    move(world.manager, assessment, "scoping");
    String why = "The component handles marketing content only and is outside the boundary.";
    for (int round = 0; round < 6; round++) {
      // Every other round is the first decision on its component, the others replace one.
      String component = "site-" + round / 2;
      var first =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () -> scope(world.manager, assessment, component, "out", why).statusCode());
      var second =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () -> scope(world.manager2, assessment, component, "out", why).statusCode());
      assertThat(List.of(first.join(), second.join())).isSubsetOf(201, 409).contains(201);
      assertThat(
              Fixtures.text(
                  "SELECT string_agg(d.review_id::text, ',' ORDER BY d.review_id::text) FROM psc.scope_decision d"
                      + " WHERE d.version_id = ?::uuid AND d.approval_state = 'pending'",
                  version))
          .isEqualTo(
              Fixtures.text(
                  "SELECT string_agg(id::text, ',' ORDER BY id::text) FROM psc.review_task WHERE version_id = ?::uuid"
                      + " AND kind = 'scope_approval' AND status IN ('open', 'assigned')",
                  version));
    }
  }
}
