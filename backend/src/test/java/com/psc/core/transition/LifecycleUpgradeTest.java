package com.psc.core.transition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Containers;
import com.psc.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Assessments from before V45, written directly into tables as that program did, stay as they are
 * through the upgrade, and the open ones go on by the new way.
 */
class LifecycleUpgradeTest {

  private static final String DB = "psc_lifecycle_upgrade_test";
  private static final String TENANT = id(1);
  private static final String FIRST = id(21);
  private static final String SECOND = id(22);

  /** Every table V45 touches or that a past assessment consists of. */
  private static final List<String> TABLES =
      List.of(
          "assessment",
          "assessment_version",
          "assessment_pack",
          "requirement_status",
          "requirement_status_history",
          "lifecycle_history",
          "scope_decision",
          "review_task");

  private static String id(int n) {
    return "00000000-0000-4000-8000-%012d".formatted(n);
  }

  @Test
  void assessmentsFromBeforeStayAsTheyAreAndGoOn() throws Exception {
    databaseBefore();
    final Map<String, String> before = rows();
    assertThat(before).hasSizeGreaterThan(12);

    flyway().load().migrate();

    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      for (Map.Entry<String, String> row : rows().entrySet()) {
        // A later file may add columns; what was there is the same, and nothing is new.
        assertThat(before).containsKey(row.getKey());
        try (ResultSet rs =
            s.executeQuery(
                "SELECT '%s'::jsonb @> '%s'::jsonb"
                    .formatted(row.getValue(), before.get(row.getKey())))) {
          rs.next();
          assertThat(rs.getBoolean(1)).as(row.getKey()).isTrue();
        }
      }
    }
    assertThat(rows()).hasSameSizeAs(before);

    // The approval that made the second version does not count again, nor does the past change.
    refused(
        3,
        "SELECT psc.create_next_assessment_version('%s', gen_random_uuid(), '1', '{}', 'Again')"
            .formatted(id(31)),
        "psc:version_without_request");
    refused(
        2,
        "SELECT psc.apply_lifecycle_transition('%s', 9, 'monitoring', '%s', NULL, '%s')"
            .formatted(FIRST, id(2), met("edge_allowed")),
        "psc:version_immutable");
    // Nobody rewrites the closed ones, not even the administrator of the database.
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      for (String closed : List.of(FIRST, id(23))) {
        for (String sql :
            List.of(
                "UPDATE psc.assessment_version SET lifecycle_state = 'scoping' WHERE id = '%s'",
                "UPDATE psc.scope_decision SET approval_state = 'superseded' WHERE version_id = '%s'",
                "UPDATE psc.requirement_status SET testing = 'completed' WHERE version_id = '%s'",
                "UPDATE psc.requirement_status_history SET to_value = 'x' WHERE version_id = '%s'",
                "UPDATE psc.lifecycle_history SET to_state = 'x' WHERE version_id = '%s'",
                "DELETE FROM psc.lifecycle_history WHERE version_id = '%s'",
                "INSERT INTO psc.lifecycle_history (id, tenant_id, version_id, from_state,"
                    + " to_state, actor_id, predicates) SELECT gen_random_uuid(), tenant_id, id,"
                    + " 'cancelled', 'scoping', created_by, '[]' FROM psc.assessment_version"
                    + " WHERE id = '%s'")) {
          assertThatThrownBy(() -> s.execute(sql.formatted(closed)))
              .as(sql)
              .hasMessageContaining("psc:");
        }
      }
    }
    // Not even the one step of a completed version, once another has followed it.
    for (String sql :
        List.of(
            "UPDATE psc.assessment_version SET lifecycle_state = 'monitoring' WHERE id = '%s'",
            "INSERT INTO psc.lifecycle_history (id, tenant_id, version_id, from_state, to_state,"
                + " actor_id, predicates) SELECT gen_random_uuid(), tenant_id, id,"
                + " 'approved_readiness', 'monitoring', created_by, '[]'"
                + " FROM psc.assessment_version WHERE id = '%s'")) {
      try (Connection c = superuser(DB);
          Statement s = c.createStatement()) {
        assertThatThrownBy(() -> s.execute(sql.formatted(FIRST)))
            .as(sql)
            .hasMessageContaining("psc:version_immutable");
      }
    }
    assertThat(rows()).hasSameSizeAs(before);

    // The open one names the systems it rests on (V46), and then takes its next step.
    String step =
        "SELECT psc.apply_lifecycle_transition('%s', 3, 'scope_review', '%s', NULL, '%s')"
            .formatted(
                SECOND,
                id(2),
                met(
                    "scope_decisions_proposed",
                    "profile_fixed",
                    "profile_current",
                    "changes_confirmed"));
    try (Connection c = app(2);
        Statement s = c.createStatement()) {
      assertThatThrownBy(() -> s.execute(step)).hasMessageContaining("Detail: profile_fixed");
    }
    describe();
    try (Connection c = app(2);
        Statement s = c.createStatement()) {
      s.execute(step);
      c.commit();
    }
    assertThat(rows()).hasSize(before.size() + 1);
  }

  /** A confirmed architecture of the environment, and the profile that fixes it. */
  private static void describe() throws SQLException {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SET LOCAL session_replication_role = replica");
      s.execute(
          "INSERT INTO psc.architecture_version (id, tenant_id, environment_id, version_no,"
              + " created_by) VALUES ('%s', '%s', '%s', 1, '%s')"
                  .formatted(id(61), TENANT, id(7), id(2)));
      s.execute(
          "INSERT INTO psc.architecture_decision (architecture_id, tenant_id, decision, decided_by)"
              + " VALUES ('%s', '%s', 'confirm', '%s')".formatted(id(61), TENANT, id(3)));
      s.execute(
          "INSERT INTO psc.assessment_profile (id, tenant_id, version_id, architecture_id, facts,"
              + " recorded_by) VALUES ('%s', '%s', '%s', '%s', '{}', '%s')"
                  .formatted(id(62), TENANT, SECOND, id(61), id(2)));
      c.commit();
    }
  }

  /** Every version of the past is closed, and the one step that is left is taken as a whole. */
  @Test
  void whatIsOverIsClosed() throws Exception {
    databaseBefore();
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      assessment(s, 18);
      version(s, 18, 28, 1);
      s.execute(
          "UPDATE assessment_version SET lifecycle_state = 'cancelled' WHERE id = '%s'"
              .formatted(id(28)));
      assessment(s, 19);
      version(s, 19, 29, 1);
      version(s, 19, 30, 2);
      s.execute("UPDATE assessment SET current_version_no = 2 WHERE id = '" + id(19) + "'");
      s.execute(
          "UPDATE assessment_version SET lifecycle_state = 'approved_readiness',"
              + " immutable_at = now(), closed_reason = 'completed' WHERE id = '%s'"
                  .formatted(id(30)));
    }

    // An entry from before that the state never followed.
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      assessment(s, 118);
      version(s, 118, 128, 1);
      // One that never became the current version.
      version(s, 118, 129, 2);
      s.execute(
          "UPDATE assessment_version SET lifecycle_state = 'approved_readiness',"
              + " immutable_at = now(), closed_reason = 'completed' WHERE id = '%s'"
                  .formatted(id(128)));
      s.execute(
          "INSERT INTO lifecycle_history (id, tenant_id, version_id, from_state, to_state, actor_id,"
              + " predicates) VALUES (gen_random_uuid(), '%s', '%s', 'approved_readiness',"
                  .formatted(TENANT, id(128))
              + " 'monitoring', '%s', '[]')".formatted(id(2)));
    }

    flyway().load().migrate();

    String step =
        "UPDATE psc.assessment_version SET lifecycle_state = 'monitoring' WHERE id = '%s'";
    String entry =
        "INSERT INTO psc.lifecycle_history (id, tenant_id, version_id, from_state, to_state,"
            + " actor_id, predicates) SELECT gen_random_uuid(), tenant_id, id,"
            + " 'approved_readiness', 'monitoring', created_by, '[]'"
            + " FROM psc.assessment_version WHERE id = '%s'";
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      for (var closed :
          Map.of(id(28), "cancelled", id(29), "superseded", id(129), "superseded").entrySet()) {
        try (ResultSet rs =
            s.executeQuery(
                "SELECT closed_reason FROM psc.assessment_version WHERE immutable_at IS NOT NULL"
                    + " AND id = '%s'".formatted(closed.getKey()))) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getString(1)).isEqualTo(closed.getValue());
        }
        assertThatThrownBy(() ->
                s.execute(
                    "UPDATE psc.requirement_status SET testing = 'completed'"
                        + " WHERE version_id = '%s'".formatted(closed.getKey())))
            .hasMessageContaining("psc:version_immutable");
      }
      assertThatThrownBy(() -> s.execute(step.formatted(id(128))))
          .hasMessageContaining("psc:version_immutable");
      for (String half : List.of(step, entry)) {
        assertThatThrownBy(() -> s.execute(half.formatted(id(30))))
            .as(half)
            .hasMessageContaining("psc:version_immutable");
      }
    }
    try (Connection c = app(2);
        Statement s = c.createStatement()) {
      s.execute(
          "SELECT psc.apply_lifecycle_transition('%s', 1, 'monitoring', '%s', NULL, '%s')"
              .formatted(id(30), id(2), met("edge_allowed")));
      c.commit();
    }
  }

  /** No answer from before counts, whatever the times say; every waiting version has a question. */
  @Test
  void theProfileIsAskedForAnew() throws Exception {
    databaseBefore();
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      for (int assessment : new int[] {13, 14, 15, 16, 17}) {
        assessment(s, assessment);
      }
      // Approved; approved, then asked again and cancelled; asked in the first round only; approved
      // in the second round; and one of which the first round's question is still open.
      profile(s, 14, 24, new int[] {1}, "1 approve");
      profile(s, 15, 25, new int[] {1, 5}, "1 approve", "5 cancel");
      profile(s, 16, 26, new int[] {1, 5}, "1 approve", "2 approve");
      profile(s, 17, 27, new int[] {1, 5}, "1 approve", "5 approve");
      profile(s, 13, 20, new int[] {1, 5}, "1 open");
    }

    flyway().load().migrate();

    for (int version : new int[] {20, 24, 25, 26, 27}) {
      // User 2 took the step the first time and user 3 the second time: the other one answers.
      int other = version == 24 ? 3 : 2;
      String answer = "SELECT psc.profile_answer('%s', '%s')".formatted(TENANT, id(version));
      refused(5 - other, confirm(version, 5 - other), "review_task_check2");
      try (Connection c = app(other);
          Statement s = c.createStatement()) {
        try (ResultSet rs = s.executeQuery(answer)) {
          rs.next();
          assertThat(rs.getString(1)).as(id(version)).isNull();
        }
        assertThat(s.executeUpdate(confirm(version, other))).as(id(version)).isEqualTo(1);
        try (ResultSet rs = s.executeQuery(answer)) {
          rs.next();
          assertThat(rs.getString(1)).as(id(version)).isEqualTo("approve");
        }
        c.commit();
      }
    }
  }

  /** Nothing old proves who approved what, so an approved exclusion is asked about again. */
  @Test
  void anOldExclusionIsApprovedAnew() throws Exception {
    databaseBefore();
    String approved = "'decided', 'approve', '%s', timestamptz '2026-12-02'".formatted(id(3));
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      assessment(s, 13);
      version(s, 13, 20, 1);
      assessment(s, 114);
      version(s, 114, 121, 1);
      s.execute("SET session_replication_role = replica");
      exclusion(s, 71, 20, approved);
      exclusion(s, 72, 20, "'open', NULL, NULL, NULL");
      // What is over stays as it is, even if it names the review of another version.
      exclusion(s, 73, 121, approved);
      s.execute(
          "UPDATE scope_decision SET review_id = '%s' WHERE id = '%s'".formatted(id(171), id(73)));
      s.execute(
          "INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
              + " subject_type, subject_ref, requested_by, payload, status, due_at, expires_at)"
              + " VALUES ('%s', '%s', '%s', '%s', '%s', 'profile_confirmation',"
                  .formatted(id(174), TENANT, id(121), id(114), id(6))
              + " 'assessment_version', '%s', '%s', '{}', 'open', now(), now())"
                  .formatted(id(121), id(2)));
      s.execute(
          "UPDATE assessment_version SET immutable_at = now(), closed_reason = 'completed',"
              + " lifecycle_state = 'approved_readiness' WHERE id = '%s'".formatted(id(121)));
    }

    // From V46 on it needs evidence as well.
    flyway().target("45").load().migrate();

    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      // The company's audit trail says what the upgrade did, and reviewers are told.
      try (ResultSet rs =
          s.executeQuery(
              "SELECT (SELECT count(*) FROM psc.audit_event WHERE action = 'supersedeScopeDecision'"
                  + " AND subject_id IN ('%s', '%s')), (SELECT count(*) FROM psc.audit_event"
                      .formatted(id(71), id(72))
                  + " WHERE action = 'cancelReviewTask' AND subject_id = '%s')".formatted(id(172))
                  + ", (SELECT count(*) FROM psc.review_task r JOIN psc.audit_event a ON"
                  + " a.subject_id = r.id::text AND a.action = 'raiseReviewTask' AND a.details ->>"
                  + " 'raisedBy' = 'upgrade_V45' JOIN psc.outbox_event o ON o.subject_id = r.id::text"
                  + " AND o.event_type = 'review.created' WHERE r.version_id = '%s')"
                      .formatted(id(20)))) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(2);
        assertThat(rs.getInt(2)).isEqualTo(1);
        assertThat(rs.getInt(3)).isGreaterThanOrEqualTo(2);
      }
    }
    try (Connection c = app(3);
        Statement s = c.createStatement()) {
      assertThat(scope(s, 121)).containsExactly("c73 accepted decided");
      try (ResultSet rs =
          s.executeQuery(
              "SELECT status, row_version FROM psc.review_task WHERE id = '%s'"
                  .formatted(id(174)))) {
        rs.next();
        assertThat(rs.getString(1)).isEqualTo("open");
        assertThat(rs.getLong(2)).isEqualTo(1);
      }
      assertThat(scope(s, 20))
          .containsExactly(
              "c71 pending open",
              "c71 superseded decided",
              "c72 pending open",
              "c72 superseded cancelled");
      s.execute(
          "UPDATE psc.review_task SET status = 'decided', decision = 'approve', decided_at = now(),"
              + " decided_by = '%s' WHERE version_id = '%s' AND status = 'open'"
                  .formatted(id(3), id(20)));
      s.execute(
          "SELECT psc.decide_scope_decision(id, review_id, true) FROM psc.scope_decision"
              + " WHERE version_id = '%s' AND approval_state = 'pending'".formatted(id(20)));
      try (ResultSet rs =
          s.executeQuery(
              "SELECT count(*) FILTER (WHERE psc.scope_approval_stands(tenant_id, id)),"
                  + " count(*) FILTER (WHERE person_decided)"
                  + " FROM psc.scope_decision WHERE version_id IN ('%s', '%s')"
                      .formatted(id(20), id(121)))) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(2);
        // A person had decided on them, so the AI replaces none.
        assertThat(rs.getInt(2)).isEqualTo(2);
      }
      c.rollback();
    }
  }

  private static List<String> scope(Statement s, int version) throws SQLException {
    List<String> found = new java.util.ArrayList<>();
    try (ResultSet rs =
        s.executeQuery(
            "SELECT concat_ws(' ', d.component_ref, d.approval_state, r.status)"
                + " FROM psc.scope_decision d JOIN psc.review_task r ON r.id = d.review_id"
                + " WHERE d.version_id = '%s' ORDER BY 1".formatted(id(version)))) {
      while (rs.next()) {
        found.add(rs.getString(1));
      }
    }
    return found;
  }

  private static void exclusion(Statement s, int decision, int version, String review)
      throws SQLException {
    s.execute(
        "INSERT INTO scope_decision (id, tenant_id, version_id, component_ref, category, decision,"
            + " justification, approval_state, proposed_by, review_id, created_at) VALUES ('%s',"
                .formatted(id(decision))
            + " '%s', '%s', 'c%d', 'other', 'out', 'Not in use', 'accepted', '%s', '%s',"
                .formatted(TENANT, id(version), decision, id(2), id(decision + 100))
            + " '2026-12-01')");
    s.execute(
        "INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
            + " subject_type, subject_ref, requested_by, payload, due_at, expires_at, status,"
            + " decision, decided_by, decided_at) VALUES ('%s', '%s', '%s', '%s', '%s',"
                .formatted(id(decision + 100), TENANT, id(version), id(version - 7), id(6))
            + " 'scope_approval', 'scope_decision', '%s', '%s', '{}', now(), now(), %s)"
                .formatted(id(decision), id(2), review));
  }

  private static String confirm(int version, int user) {
    return "UPDATE psc.review_task SET status = 'decided', decision = 'approve', decided_at = now(),"
        + " decided_by = '%s' WHERE version_id = '%s' AND status = 'open'"
            .formatted(id(user), id(version));
  }

  /** A database of its own with the past in it, at the last version before this change. */
  private static void databaseBefore() throws SQLException {
    try (Connection c = superuser("psc");
        Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS " + DB);
      s.execute("CREATE DATABASE " + DB + " OWNER psc_owner");
    }
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
      s.execute("CREATE SCHEMA psc AUTHORIZATION psc_owner");
      s.execute(
          "GRANT USAGE ON SCHEMA psc TO psc_app, psc_pack_admin, psc_audit, psc_audit_verifier,"
              + " psc_audit_restore, psc_admin");
    }
    flyway().target("44").load().migrate();
    past();
  }

  /** A completed version, the open one that followed it in scoping, and a cancelled assessment. */
  private static void past() throws SQLException {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      s.execute("INSERT INTO tenant (id, name, geography) VALUES ('" + TENANT + "', 't', 'test')");
      s.execute(
          "INSERT INTO identity_provider (id, tenant_id, issuer) VALUES ('%s', '%s', 'https://i')"
              .formatted(id(4), TENANT));
      for (int user : new int[] {2, 3}) {
        s.execute(
            "INSERT INTO app_user (id, identity_provider_id, subject) VALUES ('%s', '%s', 'u%d')"
                .formatted(id(user), id(4), user));
      }
      s.execute(
          "INSERT INTO organization (id, tenant_id, name) VALUES ('%s', '%s', 'o')"
              .formatted(id(5), TENANT));
      s.execute(
          "INSERT INTO product (id, tenant_id, organization_id, name) VALUES ('%s', '%s', '%s', 'p')"
              .formatted(id(6), TENANT, id(5)));
      s.execute(
          "INSERT INTO environment (id, tenant_id, product_id, name, kind)"
              + " VALUES ('%s', '%s', '%s', 'e', 'test')".formatted(id(7), TENANT, id(6)));
      s.execute("INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES ('p', 's', 'n')");
      String digest = "a".repeat(64);
      s.execute(
          "INSERT INTO rules_runtime_version VALUES ('1', '" + digest + "', '" + digest + "')");
      s.execute(
          "INSERT INTO pack_version (id, pack_id, pack_version, state, standard_version,"
              + " bundle_sha256, signing_key_id, signature, manifest, platform_api_range,"
              + " rules_runtime_range, installed_by) VALUES ('%s', 'p', '1.0.0', 'published', '1',"
                  .formatted(id(8))
              + " '"
              + digest
              + "', 'k', 's', '{}', '*', '*', 'o')");
      s.execute(
          "INSERT INTO requirement (pack_version_id, requirement_id, level, short_title, critical,"
              + " assessable, ordinal) VALUES ('%s', 'R-1', 1, 'One', false, true, 1)"
                  .formatted(id(8)));
      for (int assessment : new int[] {11, 12}) {
        assessment(s, assessment);
      }
      version(s, 11, 21, 1);
      version(s, 12, 23, 1);
      s.execute(
          "INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
              + " subject_type, subject_ref, requested_by, payload, status, due_at, expires_at,"
              + " decision, decided_by, decided_at) VALUES ('%s', '%s', '%s', '%s', '%s',"
                  .formatted(id(31), TENANT, FIRST, id(11), id(6))
              + " 'migration_approval', 'assessment_version', '%s', '%s',".formatted(FIRST, id(2))
              + " '{\"targetPackVersionId\":\"%s\"}', 'decided', now(), now(), 'approve', '%s',"
                  .formatted(id(8), id(3))
              + " now())");
      s.execute(
          "UPDATE assessment_version SET lifecycle_state = 'approved_readiness', row_version = 9,"
              + " immutable_at = now(), closed_reason = 'completed' WHERE id = '"
              + FIRST
              + "'");
      s.execute(
          "UPDATE assessment_version SET lifecycle_state = 'cancelled', immutable_at = now(),"
              + " closed_reason = 'cancelled' WHERE id = '"
              + id(23)
              + "'");
      version(s, 11, 22, 2);
      s.execute("UPDATE assessment SET current_version_no = 2 WHERE id = '" + id(11) + "'");
      s.execute("UPDATE assessment_version SET row_version = 3 WHERE id = '" + SECOND + "'");
    }
  }

  private static void assessment(Statement s, int assessment) throws SQLException {
    s.execute(
        "INSERT INTO assessment (id, tenant_id, product_id, environment_id, name,"
            + " current_version_no, created_by) VALUES ('%s', '%s', '%s', '%s', 'a', 1, '%s')"
                .formatted(id(assessment), TENANT, id(6), id(7), id(2)));
  }

  private static void version(Statement s, int assessment, int version, int no)
      throws SQLException {
    s.execute(
        "INSERT INTO assessment_version (id, tenant_id, assessment_id, version_no,"
            + " supersedes_version_no, lifecycle_state, rules_runtime_version, pins, created_by)"
            + " VALUES ('%s', '%s', '%s', %d, %s, 'scoping', '1', '{}', '%s')"
                .formatted(
                    id(version), TENANT, id(assessment), no, no == 1 ? "NULL" : no - 1, id(2)));
    s.execute(
        "INSERT INTO assessment_pack VALUES ('%s', '%s', '%s')"
            .formatted(TENANT, id(version), id(8)));
    s.execute(
        "INSERT INTO requirement_status (tenant_id, version_id, requirement_id, pack_version_id,"
            + " critical, ordinal, applicability, evidence_collection, evidence_validation,"
            + " testing, finding, remediation, approval) VALUES ('%s', '%s', 'R-1', '%s', false, 1,"
                .formatted(TENANT, id(version), id(8))
            + " 'applicable', 'collected', 'sufficient', 'not_required', 'not_satisfied', 'none',"
            + " 'not_required')");
    s.execute(
        "INSERT INTO requirement_status_history (id, tenant_id, version_id, requirement_id,"
            + " dimension, from_value, to_value, proposed_value, verdict, source, row_version)"
            + " VALUES ('%s', '%s', '%s', 'R-1', 'finding', 'not_assessed', 'not_satisfied',"
                .formatted(id(version + 40), TENANT, id(version))
            + " 'not_satisfied', 'allowed', 'core', 1)");
    // A step with a condition that the database would not take today.
    s.execute(
        "INSERT INTO lifecycle_history (id, tenant_id, version_id, from_state, to_state, actor_id,"
            + " predicates) VALUES ('%s', '%s', '%s', 'profile_confirmation', 'scoping', '%s',"
                .formatted(id(version + 20), TENANT, id(version), id(2))
            + " '[{\"predicate\":\"old\",\"result\":\"met\"}]')");
    s.execute(
        "INSERT INTO scope_decision (id, tenant_id, version_id, component_ref, category, decision,"
            + " justification, approval_state, proposed_by) VALUES ('%s', '%s', '%s', 'shop',"
                .formatted(id(version + 30), TENANT, id(version))
            + " 'other', 'in', 'It takes the orders', 'not_required', '%s')".formatted(id(2)));
  }

  /** In the confirmation of its profile since these hours, asked at these ones. */
  private static void profile(
      Statement s, int assessment, int version, int[] entered, String... asked)
      throws SQLException {
    s.execute("SET session_replication_role = replica"); // the times are the point here
    s.execute(
        "INSERT INTO assessment_version (id, tenant_id, assessment_id, version_no, lifecycle_state,"
            + " rules_runtime_version, pins, created_by) VALUES ('%s', '%s', '%s', 1,"
                .formatted(id(version), TENANT, id(assessment))
            + " 'profile_confirmation', '1', '{}', '%s')".formatted(id(2)));
    String at = "timestamptz '2026-12-01 0%s:00:00Z'";
    for (int hour : entered) {
      s.execute(
          "INSERT INTO lifecycle_history (id, tenant_id, version_id, from_state, to_state,"
              + " actor_id, predicates, created_at) VALUES (gen_random_uuid(), '%s', '%s',"
                  .formatted(TENANT, id(version))
              + " 'discovery', 'profile_confirmation', '%s', '[]', %s)"
                  .formatted(id(hour == 1 ? 2 : 3), at.formatted(hour)));
    }
    for (String one : asked) {
      String[] part = one.split(" ");
      s.execute(
          "INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
              + " subject_type, subject_ref, requested_by, payload, due_at, expires_at, created_at,"
              + " status, decision, decided_by, decided_at) VALUES (gen_random_uuid(), '%s', '%s',"
                  .formatted(TENANT, id(version))
              + " '%s', '%s', 'profile_confirmation', 'assessment_version', '%s', '%s', '{}',"
                  .formatted(id(assessment), id(6), id(version), id(2))
              + " now(), now(), %s, ".formatted(at.formatted(part[0]))
              + (!"approve".equals(part[1])
                  ? ("cancel".equals(part[1]) ? "'cancelled'" : "'open'") + ", NULL, NULL, NULL)"
                  : "'decided', 'approve', '%s', now())".formatted(id(3))));
    }
    s.execute("SET session_replication_role = DEFAULT");
  }

  private static Map<String, String> rows() throws SQLException {
    Map<String, String> rows = new TreeMap<>();
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      for (String table : TABLES) {
        try (ResultSet rs =
            s.executeQuery("SELECT to_jsonb(t)::text FROM psc." + table + " t ORDER BY 1")) {
          int n = 0;
          while (rs.next()) {
            rows.put(table + " " + n++, rs.getString(1));
          }
        }
      }
    }
    return rows;
  }

  private static String met(String... names) {
    return List.of(names).stream()
        .map(n -> "{\"predicate\":\"" + n + "\",\"result\":\"met\"}")
        .collect(java.util.stream.Collectors.joining(",", "[", "]"));
  }

  private static void refused(int user, String sql, String reason) throws SQLException {
    try (Connection c = app(user);
        Statement s = c.createStatement()) {
      assertThatThrownBy(() -> s.execute(sql)).as(sql).hasMessageContaining(reason);
      c.rollback();
    }
  }

  private static Connection app(int user) throws SQLException {
    Connection c = DriverManager.getConnection(url(DB), "psc_app", IntegrationTest.APP_PASSWORD);
    c.setAutoCommit(false);
    try (Statement s = c.createStatement()) {
      s.execute(
          "SELECT set_config('app.tenant_id', '%s', true), set_config('app.user_id', '%s', true)"
              .formatted(TENANT, id(user)));
    }
    return c;
  }

  private static FluentConfiguration flyway() {
    return Flyway.configure()
        .dataSource(url(DB), "psc_owner", IntegrationTest.OWNER_PASSWORD)
        .schemas("psc")
        .defaultSchema("psc")
        .createSchemas(false)
        .locations("classpath:db/migration");
  }

  private static String url(String db) {
    return Containers.jdbcUrl().replaceAll("/psc$", "/" + db);
  }

  private static Connection superuser(String db) throws SQLException {
    return DriverManager.getConnection(
        url(db), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
  }
}
