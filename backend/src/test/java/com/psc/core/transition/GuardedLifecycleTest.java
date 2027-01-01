package com.psc.core.transition;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.scope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Lifecycle and scope change only through the functions of V45, also for the program itself. */
class GuardedLifecycleTest extends IntegrationTest {

  private static final String MET = met("edge_allowed");

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  @Autowired private LifecycleConditions conditions;
  @Autowired private VersionLookup versions;
  @Autowired private PlatformTransactionManager transactions;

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
    List<String> states = states();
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
            "'[{\"predicate\":\"edge_allowed\"}]'",
            "'[{\"predicate\":\"edge_allowed\",\"result\":\"not_met\"}]'",
            met("p"),
            met("edge_allowed", "edge_allowed"))) {
      refused(me, step("discovery", me, conditions), "psc:lifecycle_conditions");
    }
    refused(me, step("discovery", me, MET).replace(", 1,", ", 7,"), "psc:stale_row_version");
    refused(me, step("discovery", me, MET).replace(", 1,", ", NULL,"), "psc:stale_row_version");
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
    // Decided earlier, the decision does not follow later.
    String asItWas =
        "UPDATE psc.review_task SET status = ?, decision = ?, decided_by = ?::uuid, decided_at ="
            + " ?::timestamptz, decided_txid = NULL WHERE id = ?::uuid";
    String assessor = world.assessor.userId().toString();
    Fixtures.asBefore(asItWas, "decided", "approve", assessor, "2026-12-01", review);
    refused(world.assessor.userId(), approve.formatted(id, review), "psc:scope_review_required");
    Fixtures.asBefore(asItWas, "open", null, null, null, review);
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.text("SELECT approval_state FROM psc.scope_decision WHERE id = ?::uuid", id))
        .isEqualTo("accepted");

    // Data from before V45 could say "accepted" without an approval: the step is refused.
    created(
        scope(world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It takes the orders"));
    move(world.manager, assessment, "scope_review");
    String on = "UPDATE psc.assessment_version SET row_version = 1 WHERE id = ?::uuid";
    Fixtures.exec(on, version);
    String step = step("applicability", me, met(needed("scope_review", "applicability")));
    passes(me, step);
    // A second question about the same decision: whatever became of it, the first answer is none.
    try (Connection c = app(world.tenant.id().toString(), me)) {
      c.createStatement()
          .execute(
              TASK.formatted(
                  "scope_approval",
                  "scope_decision",
                  "'" + id + "'",
                  version,
                  "'open', NULL, NULL, NULL"));
      c.commit();
    }
    refused(me, step, "Detail: exclusions_supported");
    Fixtures.exec(
        "UPDATE psc.review_task SET status = 'cancelled' WHERE status = 'open' AND subject_ref = ?",
        id);
    refused(me, step, "Detail: exclusions_supported");
    Fixtures.asBefore(
        "DELETE FROM psc.review_task WHERE status = 'cancelled' AND subject_ref = ?", id);
    passes(me, step);
    for (String wrong :
        List.of(
            "review_id = NULL",
            "approved_txid = NULL",
            "review_id = '" + profile + "'",
            "proposed_by = '" + world.assessor.userId() + "'")) {
      String undo =
          Fixtures.text(
              "SELECT format('review_id = %L, proposed_by = %L, approval_state = %L, approved_txid = %L', review_id,"
                  + " proposed_by, approval_state, approved_txid)"
                  + " FROM psc.scope_decision WHERE id = ?::uuid",
              id);
      Fixtures.asBefore("UPDATE psc.scope_decision SET " + wrong + " WHERE id = ?::uuid", id);
      refused(me, step, "Detail: exclusions_supported");
      assertThat(AssessmentWorld.transition(world.manager, assessment, "applicability").body())
          .contains("LIFECYCLE_SCOPE_NOT_APPROVED");
      Fixtures.asBefore("UPDATE psc.scope_decision SET " + undo + " WHERE id = ?::uuid", id);
    }
  }

  /** Capitals make no other component, and no review stays behind without its decision. */
  @Test
  void oneDecisionPerComponentWhateverTheCapitals() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    assertThat(decide(world.owner, openProfile(), "approve").statusCode()).isEqualTo(200);
    move(world.manager, assessment, "scoping");
    final UUID me = world.manager.userId();
    String tenant = world.tenant.id().toString();
    try (Connection first = app(tenant, me);
        Connection second = app(tenant, me);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      first.createStatement().execute(record("in", me, "NULL").replace("'shop'", "'Shop'"));
      var waiting = pool.submit(() -> second.createStatement().execute(record("in", me, "NULL")));
      Thread.sleep(300);
      assertThat(waiting.isDone()).isFalse();
      first.commit();
      waiting.get(20, java.util.concurrent.TimeUnit.SECONDS);
      second.commit();
    }
    assertThat(
            Fixtures.text(
                "SELECT string_agg(component_ref, ',') FROM psc.scope_decision"
                    + " WHERE version_id = ?::uuid AND approval_state <> 'superseded'",
                version))
        .isEqualTo("shop");

    // Two of them, as they could come about before V45: both are replaced together.
    Fixtures.asBefore(
        "INSERT INTO psc.scope_decision (id, tenant_id, version_id, component_ref, category,"
            + " decision, justification, approval_state, proposed_by) SELECT gen_random_uuid(),"
            + " tenant_id, id, 'sHop', 'other', 'in', 'In use', 'not_required', created_by"
            + " FROM psc.assessment_version WHERE id = ?::uuid",
        version);
    String look =
        "SELECT psc.lifecycle_condition_holds('%s', '%s', 'exclusions_supported')"
            .formatted(tenant, version);
    assertThat(Fixtures.text(look)).isEqualTo("f");
    created(scope(world.manager, assessment, "SHOP", "in", "It is in use after all, both of it."));
    assertThat(Fixtures.text(look)).isNull(); // the rest is for the rules engine
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.scope_decision WHERE version_id = ?::uuid"
                    + " AND approval_state <> 'superseded'",
                version))
        .isEqualTo(1);

    created(scope(world.manager, assessment, "SHOP", "out", "It is not in use any more at all."));
    refused(me, record("in", me, "NULL"), "psc:scope_review_open");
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
    // One that expired is over as well.
    String late = request("migration_approval", "x");
    Fixtures.asBefore("UPDATE psc.review_task SET status = 'expired' WHERE id = ?::uuid", late);
    for (String status : List.of("decided", "open")) {
      refused(
          world.owner.userId(),
          decided(world.owner.userId(), late, "approve")
              .replaceFirst("'decided'", "'" + status + "'"),
          "psc:review_closed");
    }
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

  /** The names the program records are the ones the database asks for, for every edge. */
  @Test
  void theProgramAndTheDatabaseKnowTheSameConditions() throws Exception {
    TenantContext context =
        new TenantContext(
            world.tenant.id(),
            Optional.of(world.manager.userId()),
            Optional.empty(),
            Set.of(),
            false,
            Set.of());
    TransactionTemplate inTransaction = new TransactionTemplate(transactions);
    int seen = 0;
    try (Connection c = Fixtures.asOwner();
        var ask =
            c.prepareStatement(
                "SELECT string_agg(DISTINCT n, ',' ORDER BY n) FROM unnest(psc.lifecycle_conditions(?, ?)) n")) {
      for (String from : states()) {
        List<String> next = new ArrayList<>(Lifecycle.next(from));
        if (Lifecycle.COMPLETED_FROM.equals(from)) {
          next.add(Lifecycle.APPROVED);
        }
        for (String to : next) {
          String names =
              TenantContextHolder.callAs(
                  context,
                  () ->
                      inTransaction.execute(t -> {
                        VersionContext v = versions.byId(UUID.fromString(version)).orElseThrow();
                        return conditions
                            .evaluate(
                                new VersionContext(
                                    v.assessmentId(),
                                    v.versionId(),
                                    v.versionNo(),
                                    v.productId(),
                                    from,
                                    false,
                                    v.packVersionId(),
                                    v.rulesRuntime(),
                                    v.rowVersion()),
                                to)
                            .stream()
                            .map(LifecycleConditions.Condition::predicate)
                            .distinct()
                            .sorted(String.CASE_INSENSITIVE_ORDER)
                            .collect(Collectors.joining(","));
                      }));
          ask.setString(1, from);
          ask.setString(2, to);
          try (ResultSet rs = ask.executeQuery()) {
            rs.next();
            assertThat(Set.of(rs.getString(1).split(",")))
                .as(from + " -> " + to)
                .isEqualTo(Set.of(names.split(",")));
          }
          seen++;
        }
      }
    }
    assertThat(seen).isEqualTo(25);
  }

  /**
   * Conditions the program claims but that do not hold: the database looks itself, for every edge
   * that has one it can check.
   */
  @Test
  void aClaimedConditionThatDoesNotHoldIsRefused() throws Exception {
    UUID me = world.manager.userId();
    // From, to, and the first condition that the database finds not to hold.
    String[][] edges = {
      {"profile_confirmation", "scoping", "profile_confirmed"},
      {"profile_confirmation", "discovery", "profile_rejected"},
      {"scoping", "scope_review", "scope_decisions_proposed"},
      {"scope_review", "applicability", "scope_approved"},
      {"applicability", "planning", "applicability_resolved"},
      {"planning", "collection", "evidence_plan_complete"},
      {"collection", "testing_authorization", "tests_planned"},
      {"collection", "validation", "collection_attempted"},
      {"pending_test_results", "validation", "collection_attempted"},
      {"remediation", "validation", "collection_attempted"},
      {"reporting", "final_review", "draft_report"},
      {"final_review", "approved_readiness", "G12"}
    };
    for (String[] edge : edges) {
      Fixtures.exec(
          "UPDATE psc.assessment_version SET lifecycle_state = ? WHERE id = ?::uuid",
          edge[0],
          version);
      String[] names = needed(edge[0], edge[1]);
      refused(me, step(edge[1], me, met(names)), "Detail: " + edge[2]);
      // And none of them may be left out, renamed or said twice.
      refused(me, step(edge[1], me, met("p")), "psc:lifecycle_conditions");
      refused(
          me,
          step(edge[1], me, met(java.util.Arrays.copyOf(names, names.length - 1))),
          "psc:lifecycle_conditions");
      refused(
          me,
          step(edge[1], me, met((String.join(",", names) + "," + names[0]).split(","))),
          "psc:lifecycle_conditions");
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.lifecycle_history WHERE version_id = ?::uuid", version))
        .isZero();
  }

  /**
   * Waiting tests, a waiting confirmation and a hole in the plan each stop the step they concern.
   */
  @Test
  void theDatabaseSeesTestsConfirmationsAndThePlan() throws Exception {
    final UUID me = world.manager.userId();
    scoped();
    String state = "UPDATE psc.assessment_version SET lifecycle_state = ? WHERE id = ?::uuid";
    Fixtures.exec(state, "testing_authorization", version);
    String toResults =
        step(
            "pending_test_results",
            me,
            met(needed("testing_authorization", "pending_test_results")));
    passes(me, toResults);
    Fixtures.exec(
        "UPDATE psc.requirement_status SET testing = 'planned' WHERE version_id = ?::uuid"
            + " AND requirement_id = (SELECT min(requirement_id) FROM psc.requirement_status"
            + " WHERE version_id = ?::uuid)",
        version,
        version);
    refused(me, toResults, "Detail: tests_authorized_or_blocked");

    Fixtures.exec(state, "verification", version);
    String toGaps = step("gap_analysis", me, met(needed("verification", "gap_analysis")));
    passes(me, toGaps);
    Fixtures.exec(
        TASK.formatted(
            "verification_escalation",
            "requirement",
            "'x'",
            version,
            "'open', NULL," + " NULL, NULL"));
    refused(me, toGaps, "Detail: verifications_recorded");

    Fixtures.exec(state, "planning", version);
    Fixtures.exec(
        "UPDATE psc.requirement_status SET evidence_collection = 'requested'"
            + " WHERE version_id = ?::uuid",
        version);
    String toCollection = step("collection", me, met(needed("planning", "collection")));
    // No plan at all, an empty one, and one that leaves out a testing procedure.
    refused(me, toCollection, "Detail: evidence_plan_complete");
    Fixtures.exec(
        "INSERT INTO psc.evidence_plan (tenant_id, version_id) VALUES (?, ?::uuid)",
        world.tenant.id(),
        version);
    refused(me, toCollection, "Detail: evidence_plan_complete");
    String entries =
        "INSERT INTO psc.evidence_plan_entry (tenant_id, version_id, ordinal, requirement_id,"
            + " procedure_id, sources, target_component_types, methods) SELECT s.tenant_id,"
            + " s.version_id, s.ordinal, s.requirement_id, p.procedure_id, '{}', '{}', '{}'"
            + " FROM psc.requirement_status s LEFT JOIN psc.testing_procedure p ON"
            + " p.pack_version_id = s.pack_version_id AND p.requirement_id = s.requirement_id"
            + " WHERE s.version_id = ?::uuid AND (p.procedure_id = (SELECT max(q.procedure_id)"
            + " FROM psc.testing_procedure q WHERE q.pack_version_id = s.pack_version_id))"
            + " IS %s TRUE";
    Fixtures.exec(entries.formatted("NOT"), version);
    refused(me, toCollection, "Detail: evidence_plan_complete");
    Fixtures.exec(entries.formatted(""), version);
    passes(me, toCollection);
    // A requirement that is not there at all is missing just the same.
    String first =
        " WHERE version_id = ?::uuid AND requirement_id = (SELECT min(requirement_id)"
            + " FROM psc.requirement WHERE assessable AND pack_version_id ="
            + " (SELECT pack_version_id FROM psc.assessment_pack WHERE version_id = '"
            + version
            + "'))";
    Fixtures.asBefore("DELETE FROM psc.evidence_plan_entry" + first, version);
    Fixtures.asBefore("DELETE FROM psc.requirement_status" + first, version);
    refused(me, toCollection, "Detail: evidence_plan_complete");
  }

  /** Going back asks for the profile once more: what was approved before does not count again. */
  @Test
  void anApprovedProfileCountsOnlyForItsOwnRound() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String first = openProfile();
    assertThat(decide(world.owner, first, "approve").statusCode()).isEqualTo(200);
    UUID me = world.manager.userId();
    String on =
        step("scoping", me, met("profile_confirmed"))
            .replace(
                ", 1,",
                ", (SELECT row_version FROM psc.assessment_version WHERE id = '" + version + "'),");
    passes(me, on);
    // Into the step again, as a program would that forgets to ask; its time does not matter.
    Fixtures.exec(
        "INSERT INTO psc.lifecycle_history (id, tenant_id, version_id, from_state, to_state,"
            + " actor_id, created_at) SELECT gen_random_uuid(), tenant_id, version_id, 'discovery',"
            + " 'profile_confirmation', actor_id, created_at - interval '1 hour' FROM psc.lifecycle_history"
            + " WHERE version_id = ?::uuid AND to_state = 'profile_confirmation'",
        version);
    refused(me, on, "Detail: profile_confirmed");

    // Cancelling the new question does not bring the old answer back.
    String second = request("profile_confirmation", "x");
    Fixtures.exec("UPDATE psc.review_task SET status = 'cancelled' WHERE id = ?::uuid", second);
    refused(me, on, "Detail: profile_confirmed");
    // Nor within one round: an answer that another question followed is no answer any more.
    Fixtures.asBefore(
        "UPDATE psc.review_task SET profile_round = psc.profile_round(tenant_id, version_id)"
            + " WHERE version_id = ?::uuid",
        version);
    refused(me, on, "Detail: profile_confirmed");
    // A number that the upgrade could not give does not count.
    Fixtures.asBefore(
        "UPDATE psc.review_task SET profile_round = NULL WHERE version_id = ?::uuid", version);
    refused(me, on, "Detail: profile_confirmed");
  }

  /** A completion looks at the exclusions once more, also at those no step would take today. */
  @Test
  void noCompletionWithAnExclusionNobodyApproved() throws Exception {
    String look =
        "SELECT psc.lifecycle_condition_holds('%s', '%s', 'exclusions_supported')"
            .formatted(world.tenant.id(), version);
    for (String state : List.of("rejected", "pending", "accepted", "not_required")) {
      Fixtures.asBefore(
          "INSERT INTO psc.scope_decision (id, tenant_id, version_id, component_ref, category,"
              + " decision, justification, approval_state, proposed_by) SELECT gen_random_uuid(),"
              + " tenant_id, id, 'old', 'other', 'out', 'Not in use', ?, created_by"
              + " FROM psc.assessment_version WHERE id = ?::uuid",
          state,
          version);
      assertThat(Fixtures.text(look)).as(state).isEqualTo("f");
      Fixtures.asBefore("DELETE FROM psc.scope_decision WHERE version_id = ?::uuid", version);
    }
    assertThat(Fixtures.text(look)).isNull(); // the rest is for the rules engine
    assertThat(needed("final_review", "approved_readiness")).contains("exclusions_supported");
  }

  /** Two people take part, whoever the program says asked; and a review is as old as it is. */
  @Test
  void aReviewNamesWhoeverAsksForIt() throws Exception {
    UUID me = world.manager.userId();
    for (String kind : List.of("profile_confirmation", "scope_approval", "migration_approval")) {
      String task =
          TASK.formatted(
              kind,
              "scope_approval".equals(kind) ? "scope_decision" : "assessment_version",
              "v.id::text",
              version,
              "'open', NULL, NULL, NULL");
      for (String somebody : List.of("NULL", "'" + world.owner.userId() + "'")) {
        refused(me, task.replace("v.created_by", somebody), "psc:actor_mismatch");
      }
      passes(me, task);
    }
    try (Connection c = app(world.tenant.id().toString(), me);
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    TASK.formatted(
                                "migration_approval",
                                "assessment_version",
                                "v.id::text",
                                version,
                                "'open', NULL, NULL, NULL")
                            .replace("payload,", "payload, created_at, profile_round,")
                            .replace("'{}',", "'{}', now() + interval '9 days', 7,")
                        + " RETURNING created_at = now() AND profile_round IS NULL")) {
      rs.next();
      assertThat(rs.getBoolean(1)).isTrue();
      c.rollback();
    }
    String said =
        "INSERT INTO psc.status_proposal (id, tenant_id, version_id, requirement_id, dimension,"
            + " proposed_value, rationale, source, author_id, verdict, resulting_value) SELECT"
            + " gen_random_uuid(), tenant_id, version_id, requirement_id, 'evidence_validation',"
            + " 'missing', 'It is missing', 'human', '%s', 'allowed', 'missing'"
            + " FROM psc.requirement_status WHERE version_id = '"
            + version
            + "' LIMIT 1";
    refused(me, said.formatted(world.owner.userId()), "psc:actor_mismatch");
    passes(me, said.formatted(me));
  }

  /** Data from before V45 could name any review: only the one about this exclusion counts. */
  @Test
  void anExclusionDoesNotRestOnAReviewAboutSomethingElse() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile = openProfile();
    assertThat(decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    String id = UUID.randomUUID().toString();
    Fixtures.exec(
        "INSERT INTO psc.scope_decision (id, tenant_id, version_id, component_ref, category,"
            + " decision, justification, approval_state, review_id, proposed_by) SELECT ?::uuid,"
            + " tenant_id, id, 'old', 'other', 'out', 'Not in use', 'pending', ?::uuid, created_by"
            + " FROM psc.assessment_version WHERE id = ?::uuid",
        id,
        profile,
        version);
    refused(
        world.owner.userId(),
        "SELECT psc.decide_scope_decision('%s', '%s', true)".formatted(id, profile),
        "psc:scope_review_required");
  }

  /** One rule for which names are the same component. */
  @Test
  void theProgramAndTheDatabaseSeeTheSameComponents() throws Exception {
    List<String> different = new java.util.ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT n, psc.component_key(chr(n)) FROM generate_series(1, 65535) n"
                        + " WHERE n NOT BETWEEN 55296 AND 57343")) {
      while (rs.next()) {
        char name = (char) rs.getInt(1);
        String key = String.valueOf(Character.toLowerCase(Character.toUpperCase(name)));
        if (!key.equals(rs.getString(2))) {
          different.add("U+%04X".formatted((int) name));
        }
      }
    }
    assertThat(different).isEmpty();
  }

  /** What the database takes for an empty reason, the program does as well. */
  @Test
  void theProgramAndTheDatabaseSeeTheSameEmptyReasons() throws Exception {
    var empty = new java.util.TreeSet<Integer>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT n FROM generate_series(1, 1114111) n WHERE n NOT BETWEEN 55296 AND 57343"
                        + " AND NOT psc.reason_visible(chr(n))")) {
      while (rs.next()) {
        empty.add(rs.getInt(1));
      }
    }
    for (int n = 1; n <= Character.MAX_CODE_POINT; n++) {
      int type = Character.getType(n);
      boolean program = !com.psc.core.shared.web.Reasons.visible(Character.toString(n));
      if (empty.contains(n)) {
        assertThat(program).as("U+%X", n).isTrue();
      } else if (type != Character.NON_SPACING_MARK
          && type != Character.UNASSIGNED
          && type != Character.SURROGATE) {
        assertThat(program).as("U+%X", n).isFalse();
      }
    }
  }

  /** Who may decide follows from the assessment and the product, so these belong to the version. */
  @Test
  void aReviewIsAboutOneVersionAndItsProduct() throws Exception {
    UUID me = world.manager.userId();
    String task =
        TASK.formatted(
            "profile_confirmation",
            "assessment_version",
            "v.id::text",
            version,
            "'open', NULL, NULL, NULL");
    for (String column : List.of("a.product_id", "v.assessment_id")) {
      assertThat(task).contains(column + ",");
      refused(me, task.replace(column + ",", "gen_random_uuid(),"), "psc:review_mismatch");
    }
    refused(me, task.replace("'assessment_version'", "'requirement'"), "psc:review_mismatch");
    // One from before V45 does not count, nor does an answer about which somebody asked again.
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String review = openProfile();
    decideAs(world.owner.userId(), review, "approve");
    String look = "SELECT psc.profile_answer('%s', '%s')".formatted(world.tenant.id(), version);
    assertThat(Fixtures.text(look)).isEqualTo("approve");
    Fixtures.asBefore(
        "UPDATE psc.review_task SET product_id = gen_random_uuid() WHERE id = ?::uuid", review);
    assertThat(Fixtures.text(look)).isNull();
  }

  private String openProfile() {
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid AND status = 'open'"
            + " AND kind = 'profile_confirmation'",
        version);
  }

  /** What an assessment rests on (V46): each condition is looked up, whatever the program says. */
  @Test
  void theDatabaseSeesWhatTheAssessmentRestsOn() throws Exception {
    final UUID me = world.manager.userId();
    String state = "UPDATE psc.assessment_version SET lifecycle_state = ? WHERE id = ?::uuid";
    String step = step("verification", me, met(needed("validation", "verification")));
    Fixtures.exec(state, "validation", version);
    refused(me, step, "Detail: profile_fixed");
    Fixtures.exec(state, "created", version);
    scoped();
    Fixtures.exec(state, "validation", version);
    passes(me, step);

    // A component that nobody decided on, in a newer architecture.
    world.architecture(true, AssessmentWorld.COMPONENT, "ledger");
    refused(me, step, "Detail: profile_current");
    world.updateProfile(assessment);
    Fixtures.exec(
        "UPDATE psc.review_task SET status = 'cancelled' WHERE version_id = ?::uuid"
            + " AND status = 'open'",
        version);
    refused(me, step, "Detail: components_decided");

    // An exclusion without evidence, and one of which a second person said that it no longer holds.
    Fixtures.exec(
        "INSERT INTO psc.scope_decision (id, tenant_id, version_id, component_ref, decision,"
            + " justification, approval_state, proposed_by, category_of_pack) SELECT"
            + " gen_random_uuid(), tenant_id, id, 'LEDGER', 'out', 'Not in use', 'accepted',"
            + " created_by, true FROM psc.assessment_version WHERE id = ?::uuid",
        version);
    passes(me, step);
    Fixtures.asBefore(
        TASK.formatted(
            "scope_approval",
            "scope_decision",
            "(SELECT id::text FROM psc.scope_decision WHERE version_id = v.id AND decision = 'out')",
            version,
            "'decided', 'approve', '" + world.assessor.userId() + "', now()"));
    Fixtures.asBefore(
        "UPDATE psc.scope_decision s SET review_id = (SELECT r.id FROM psc.review_task r WHERE"
            + " r.subject_ref = s.id::text), approved_txid = '3' WHERE s.version_id = ?::uuid AND s.decision = 'out'",
        version);
    Fixtures.asBefore(
        "UPDATE psc.review_task SET decided_txid = '3' WHERE version_id = ?::uuid"
            + " AND kind = 'scope_approval'",
        version);
    Fixtures.exec(state, "scope_review", version);
    refused(
        me,
        step("applicability", me, met(needed("scope_review", "applicability"))),
        "Detail: exclusions_evidenced");
    Fixtures.exec(state, "validation", version);
    String question =
        Fixtures.text(
            TASK.formatted(
                    "change_confirmation",
                    "scope_decision",
                    "(SELECT id::text FROM psc.scope_decision WHERE version_id = v.id"
                        + " AND decision = 'out')",
                    version,
                    "'open', NULL, NULL, NULL")
                + " RETURNING id::text");
    refused(me, step, "Detail: changes_confirmed");
    decideAs(world.assessor.userId(), question, "reject");
    refused(me, step, "Detail: changes_confirmed");
  }

  /** In scoping, with its profile and a decision for its one component. */
  private void scoped() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid AND status = 'open'",
            version);
    assertThat(decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    move(world.manager, assessment, "scoping");
    created(
        scope(world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It takes the orders"));
    // The steps in these tests name the first state of the row.
    Fixtures.exec("UPDATE psc.assessment_version SET row_version = 1 WHERE id = ?::uuid", version);
  }

  /** The next version comes from one approved request and from nothing else. */
  @Test
  void aNextVersionNeedsItsOwnApprovedRequest() throws Exception {
    UUID me = world.manager.userId();
    String pack =
        Fixtures.text(
            "SELECT pack_version_id::text FROM psc.assessment_pack WHERE version_id = ?::uuid",
            version);
    String open = request("migration_approval", pack);
    refused(me, nextVersion(open), "psc:version_without_request");
    for (String sql :
        List.of(
            "UPDATE psc.assessment SET current_version_no = 2",
            "INSERT INTO psc.assessment_version (id, tenant_id, assessment_id, version_no,"
                + " rules_runtime_version, pins, created_by) SELECT gen_random_uuid(), tenant_id,"
                + " assessment_id, 2, rules_runtime_version, pins, created_by FROM"
                + " psc.assessment_version")) {
      refused(me, sql, "permission denied");
    }
    // Without a number it would be a first version once more.
    refused(
        me,
        "INSERT INTO psc.assessment_version (id, tenant_id, assessment_id, rules_runtime_version,"
            + " pins, created_by) SELECT gen_random_uuid(), tenant_id, assessment_id,"
            + " rules_runtime_version, pins, created_by FROM psc.assessment_version",
        "duplicate key");
    refused(
        me, "UPDATE psc.assessment SET id = gen_random_uuid()", "assessment_identity_immutable");

    UUID other = world.manager2.userId();
    decideAs(other, open, "reject");
    refused(other, nextVersion(open), "psc:version_without_request");
    // For a pack version that does not exist, and used by somebody who did not decide it.
    String wrong = request("migration_approval", UUID.randomUUID().toString());
    refused(
        other,
        decided(other, wrong, "approve") + "; " + nextVersion(wrong),
        "psc:pack_version_not_usable");
    // An approval that was left over cannot be used later.
    decideAs(other, wrong, "approve");
    refused(other, nextVersion(wrong), "psc:version_without_request");
    refused(me, nextVersion(wrong), "psc:version_without_request");
    // Whoever asks cannot approve it.
    String good = request("migration_approval", pack);
    refused(me, decided(me, good, "approve"), "review_task_check2");
    // An approved review of another kind.
    String profile = request("profile_confirmation", pack);
    decideAs(other, profile, "approve");
    refused(other, nextVersion(profile), "psc:version_without_request");

    try (Connection c = app(world.tenant.id().toString(), other)) {
      c.createStatement().execute(decided(other, good, "approve") + "; " + nextVersion(good));
      c.commit();
    }
    assertThat(
            Fixtures.text(
                "SELECT string_agg(v.version_no || ':' || v.lifecycle_state || ':'"
                    + " || coalesce(v.closed_reason, 'open'), ',' ORDER BY v.version_no) || '/'"
                    + " || a.current_version_no FROM psc.assessment_version v JOIN psc.assessment a"
                    + " ON a.id = v.assessment_id WHERE a.id = ?::uuid GROUP BY a.id",
                assessment))
        .isEqualTo("1:created:superseded,2:created:open/2");
    // Once, and no other approval for the old version counts either.
    refused(other, nextVersion(good), "psc:version_without_request");
    String late = request("migration_approval", pack);
    refused(
        other,
        decided(other, late, "approve") + "; " + nextVersion(late),
        "psc:version_request_stale");
  }

  private static final String TASK =
      "INSERT INTO psc.review_task (id, tenant_id, version_id, assessment_id, product_id,"
          + " requested_by, payload, due_at, expires_at, kind, subject_type, subject_ref, status,"
          + " decision, decided_by, decided_at) SELECT gen_random_uuid(), v.tenant_id, v.id,"
          + " v.assessment_id, a.product_id, v.created_by, '{}', now() + interval '1 day',"
          + " now() + interval '1 day', '%s', '%s', %s, %5$s FROM psc.assessment_version v JOIN"
          + " psc.assessment a ON a.id = v.assessment_id WHERE v.id = '%4$s'";

  /** Asked by the manager in their own name, as the program does. */
  private String request(String kind, String pack) throws Exception {
    String sql =
        TASK.formatted(
                    kind, "assessment_version", "v.id::text", version, "'open', NULL, NULL, NULL")
                .replace("'{}'", "'{\"targetPackVersionId\":\"" + pack + "\"}'")
            + " RETURNING id::text";
    try (Connection c = app(world.tenant.id().toString(), world.manager.userId());
        ResultSet rs = c.createStatement().executeQuery(sql)) {
      rs.next();
      String id = rs.getString(1);
      c.commit();
      return id;
    }
  }

  private void decideAs(UUID who, String review, String decision) throws Exception {
    try (Connection c = app(world.tenant.id().toString(), who)) {
      c.createStatement().execute(decided(who, review, decision));
      c.commit();
    }
  }

  private static String decided(UUID who, String review, String decision) {
    return ("UPDATE psc.review_task SET status = 'decided', decision = '%s', decided_at = now(),"
            + " decided_by = '%s' WHERE id = '%s'")
        .formatted(decision, who, review);
  }

  private static String nextVersion(String review) {
    return "SELECT psc.create_next_assessment_version('%s', gen_random_uuid(), %s, '{}', 'Again')"
        .formatted(review, "(SELECT max(version) FROM psc.rules_runtime_version)");
  }

  private void passes(UUID user, String sql) throws Exception {
    try (Connection c = app(world.tenant.id().toString(), user)) {
      c.createStatement().execute(sql);
      c.rollback();
    }
  }

  private static String met(String... names) {
    return java.util.Arrays.stream(names)
        .map(n -> "{\"predicate\":\"" + n + "\",\"result\":\"met\"}")
        .collect(Collectors.joining(",", "'[", "]'"));
  }

  /** What the database asks for; the test above compares it with what the program checks. */
  private static String[] needed(String from, String to) throws Exception {
    try (Connection c = Fixtures.asOwner();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT array_to_string(psc.lifecycle_conditions('%s', '%s'), ',')"
                        .formatted(from, to))) {
      rs.next();
      return rs.getString(1).split(",");
    }
  }

  private static List<String> states() {
    return Fixtures.text(
            "SELECT string_agg(m[1], ',') FROM pg_constraint c, regexp_matches("
                + "pg_get_constraintdef(c.oid), '''([a-z_]+)''', 'g') m"
                + " WHERE c.conname = 'assessment_version_lifecycle_state_check'")
        .transform(s -> List.of(s.split(",")));
  }

  /** Closed in the middle: neither the functions nor an open review change what is there. */
  @Test
  void aClosedVersionStaysAsItWas() throws Exception {
    move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid AND status = 'open'",
            version);
    assertThat(decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    move(world.manager, assessment, "scoping");
    created(scope(world.manager, assessment, "shop", "in", "It takes the orders"));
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

    // A next version is asked for and approved: this one is closed while it is being scoped.
    assertThat(
            world
                .manager
                .browser()
                .post("/api/v1/assessments/" + assessment + "/versions", "{\"reason\":\"Again\"}")
                .statusCode())
        .isEqualTo(202);
    String next =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE version_id = ?::uuid"
                + " AND kind = 'migration_approval' AND status = 'open'",
            version);
    assertThat(decide(world.manager2, next, "approve").statusCode()).isEqualTo(200);
    String before = everythingOfTheVersion();
    assertThat(before).contains("superseded", "marketing-site", "pending");

    UUID me = world.manager.userId();
    String row =
        Fixtures.text(
            "SELECT row_version::text FROM psc.assessment_version WHERE id = ?::uuid", version);
    for (String to : List.of("scope_review", "cancelled")) {
      refused(
          me,
          step(to, me, met("edge_allowed")).replace(", 1,", ", " + row + ","),
          "psc:version_immutable");
    }
    refused(me, record("in", me, "NULL"), "psc:version_immutable");
    // The review was open when the version closed. Deciding it changes nothing.
    decide(world.assessor, review, "approve");
    refused(
        world.assessor.userId(),
        "SELECT psc.decide_scope_decision('%s', '%s', true)".formatted(id, review),
        "psc:");
    // The approval is used up: it closes nothing again and makes no second new version.
    refused(world.manager2.userId(), nextVersion(next), "psc:version_without_request");
    assertThat(everythingOfTheVersion()).isEqualTo(before);

    // Not even the administrator of the database rewrites it.
    try (Connection c = Fixtures.superuser()) {
      for (String sql :
          List.of(
              "UPDATE psc.assessment_version SET lifecycle_state = 'scope_review' WHERE id = '%s'",
              "UPDATE psc.scope_decision SET approval_state = 'accepted' WHERE version_id = '%s'",
              "UPDATE psc.lifecycle_history SET to_state = 'cancelled' WHERE version_id = '%s'",
              "DELETE FROM psc.lifecycle_history WHERE version_id = '%s'",
              "UPDATE psc.requirement_status SET testing = 'completed' WHERE version_id = '%s'",
              "DELETE FROM psc.requirement_status WHERE version_id = '%s'",
              "DELETE FROM psc.scope_decision WHERE version_id = '%s'")) {
        assertThatThrownBy(() -> c.createStatement().executeUpdate(sql.formatted(version)))
            .as(sql)
            .hasMessageContaining("psc:");
      }
    }
    assertThat(everythingOfTheVersion()).isEqualTo(before);
  }

  /** State, steps, scope and results of the version, every column. */
  private String everythingOfTheVersion() {
    return Fixtures.text(
        "SELECT to_jsonb(v)::text || (SELECT jsonb_agg(to_jsonb(h) ORDER BY h.id)::text"
            + " FROM psc.lifecycle_history h WHERE h.version_id = v.id)"
            + " || (SELECT jsonb_agg(to_jsonb(d) ORDER BY d.id)::text"
            + " FROM psc.scope_decision d WHERE d.version_id = v.id)"
            + " || (SELECT jsonb_agg(to_jsonb(r) ORDER BY r.requirement_id)::text"
            + " FROM psc.requirement_status r WHERE r.version_id = v.id)"
            + " || (SELECT coalesce(jsonb_agg(to_jsonb(q) ORDER BY q.id)::text, '')"
            + " FROM psc.requirement_status_history q WHERE q.version_id = v.id)"
            + " FROM psc.assessment_version v WHERE v.id = ?::uuid",
        version);
  }
}
