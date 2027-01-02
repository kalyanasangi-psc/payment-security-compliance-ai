package com.psc.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every tenant table is protected by forced row-level security; the app role cannot bypass it. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class SchemaGuardTest extends IntegrationTest {

  @Test
  void everyTableWithTenantIdHasForcedRlsAndTheTenantPolicy() throws Exception {
    List<String> failures = new ArrayList<>();
    List<String> tables = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT cl.relname, cl.relrowsecurity, cl.relforcerowsecurity,"
                        + " EXISTS (SELECT 1 FROM pg_policy p WHERE p.polrelid = cl.oid"
                        + "   AND p.polname = 'tenant_isolation'"
                        + "   AND pg_get_expr(p.polqual, p.polrelid) LIKE '%app.tenant_id%'"
                        + "   AND pg_get_expr(p.polwithcheck, p.polrelid) LIKE '%app.tenant_id%')"
                        + " FROM pg_class cl JOIN pg_namespace n ON n.oid = cl.relnamespace"
                        + " JOIN pg_attribute a ON a.attrelid = cl.oid AND a.attname = 'tenant_id'"
                        + " WHERE n.nspname = 'psc' AND cl.relkind = 'r'"
                        + " AND cl.relname NOT IN ('identity_provider')")) {
      while (rs.next()) {
        tables.add(rs.getString(1));
        if (!rs.getBoolean(2) || !rs.getBoolean(3) || !rs.getBoolean(4)) {
          failures.add(rs.getString(1));
        }
      }
    }
    assertThat(tables)
        .contains(
            "membership",
            "invitation",
            "organization",
            "product",
            "environment",
            "idempotency_key",
            "audit_event");
    assertThat(failures).as("tables without forced RLS + tenant policy").isEmpty();
  }

  @Test
  void appRoleIsNotOwnerSuperuserOrBypassRls() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT rolsuper, rolbypassrls, rolcreaterole, rolcreatedb,"
                        + " (SELECT count(*) FROM pg_class cl JOIN pg_namespace n"
                        + "   ON n.oid = cl.relnamespace WHERE n.nspname = 'psc'"
                        + "   AND pg_get_userbyid(cl.relowner) = 'psc_app')"
                        + " FROM pg_roles WHERE rolname = 'psc_app'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getBoolean(1)).as("superuser").isFalse();
      assertThat(rs.getBoolean(2)).as("bypassrls").isFalse();
      assertThat(rs.getBoolean(3)).as("createrole").isFalse();
      assertThat(rs.getBoolean(4)).as("createdb").isFalse();
      assertThat(rs.getLong(5)).as("objects owned by psc_app").isZero();
    }
  }

  /** Policies are OR-ed: no policy other than tenant_isolation may apply to psc_app or PUBLIC. */
  @Test
  void noPermissivePolicyAppliesToTheAppRole() throws Exception {
    List<String> extra = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT cl.relname || '.' || p.polname FROM pg_policy p"
                        + " JOIN pg_class cl ON cl.oid = p.polrelid"
                        + " JOIN pg_namespace n ON n.oid = cl.relnamespace"
                        + " WHERE n.nspname = 'psc'"
                        + " AND NOT (cl.relname <> 'app_user' AND p.polname = 'tenant_isolation')"
                        + " AND NOT (cl.relname = 'app_user' AND p.polname = 'tenant_scoped_users')"
                        + " AND NOT (cl.relname = 'webauthn_credential' AND p.polname = 'own_credentials')"
                        + " AND (0 = ANY(p.polroles)"
                        + "      OR 'psc_app'::regrole::oid = ANY(p.polroles))")) {
      while (rs.next()) {
        extra.add(rs.getString(1));
      }
    }
    assertThat(extra).as("extra policies reachable by psc_app").isEmpty();
  }

  @Test
  void appUserHasForcedRls() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class"
                        + " WHERE oid = 'psc.app_user'::regclass")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getBoolean(1)).isTrue();
      assertThat(rs.getBoolean(2)).isTrue();
    }
  }

  /**
   * SECURITY DEFINER functions: owned by psc_owner, pinned search_path, no PUBLIC execute. The one
   * exception is the provenance facts definer, owned by the NOLOGIN reader with column-level reads
   * (V24; pinned in {@link #theProvenanceCheckRunsUnderItsOwnRoles}).
   */
  @Test
  void securityDefinerFunctionsAreLockedDown() throws Exception {
    List<String> failures = new ArrayList<>();
    int found = 0;
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT p.proname, pg_get_userbyid(p.proowner),"
                        + " coalesce(array_to_string(p.proconfig, ','), ''),"
                        + " has_function_privilege('public', p.oid, 'EXECUTE')"
                        + " FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                        + " WHERE n.nspname = 'psc' AND p.prosecdef")) {
      while (rs.next()) {
        found++;
        String name = rs.getString(1);
        String owner =
            "evidence_provenance_facts".equals(name) ? "psc_provenance_reader" : "psc_owner";
        if (!owner.equals(rs.getString(2))) {
          failures.add(name + " owner");
        }
        if (!rs.getString(3).contains("search_path=psc, pg_temp")) {
          failures.add(name + " search_path");
        }
        if (rs.getBoolean(4)) {
          failures.add(name + " executable by PUBLIC");
        }
      }
    }
    assertThat(found).isGreaterThanOrEqualTo(4);
    assertThat(failures).isEmpty();
  }

  @Test
  void appRoleHasOnlyTheExpectedWritePrivileges() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT has_table_privilege('psc_app', 'psc.audit_event', 'UPDATE'),"
                        + " has_table_privilege('psc_app', 'psc.audit_event', 'DELETE'),"
                        + " has_table_privilege('psc_app', 'psc.tenant', 'INSERT'),"
                        + " has_table_privilege('psc_app', 'psc.identity_provider', 'INSERT'),"
                        + " has_table_privilege('psc_app', 'psc.membership', 'DELETE')")) {
      assertThat(rs.next()).isTrue();
      for (int i = 1; i <= 5; i++) {
        assertThat(rs.getBoolean(i)).as("privilege " + i).isFalse();
      }
    }
  }

  /**
   * The cancel queue (V16, V17, V20): psc_app has no privilege on it at all since V20 (it queues
   * cancels only through queue_agent_run_cancel); rows stay with the definer functions.
   */
  @Test
  void appRoleMayOnlyQueueCancelsByRunTenantAndThread() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT string_agg(attname, ',' ORDER BY attname) FILTER (WHERE"
                        + " has_column_privilege('psc_app', 'psc.agent_run_pending_cancel',"
                        + " attname, 'INSERT')),"
                        + " bool_or(has_column_privilege('psc_app', 'psc.agent_run_pending_cancel',"
                        + " attname, 'SELECT') OR has_column_privilege('psc_app',"
                        + " 'psc.agent_run_pending_cancel', attname, 'UPDATE')),"
                        + " has_table_privilege('psc_app', 'psc.agent_run_pending_cancel', 'DELETE')"
                        + " FROM pg_attribute WHERE attrelid = 'psc.agent_run_pending_cancel'::regclass"
                        + " AND attnum > 0 AND NOT attisdropped")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1)).isNull();
      assertThat(rs.getBoolean(2)).isFalse();
      assertThat(rs.getBoolean(3)).isFalse();
    }
  }

  /**
   * psc_app updates agent runs through a fixed column set; since V20 that includes only the segment
   * acknowledgement (checked by the trigger), never the lost-segment columns; since V30 also the
   * number of reported model calls, which only grows; since V50 why a failed run ended, if that
   * says nothing about its requirements.
   */
  @Test
  void appRoleUpdatesAgentRunsOnlyThroughKnownColumns() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT string_agg(attname, ',' ORDER BY attname) FROM pg_attribute"
                        + " WHERE attrelid = 'psc.agent_run'::regclass AND attnum > 0"
                        + " AND NOT attisdropped"
                        + " AND has_column_privilege('psc_app', 'psc.agent_run', attname,"
                        + " 'UPDATE')")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1))
          .isEqualTo(
              "call_reports,ended_at,row_version,segment_acknowledged_at,segment_ends_at,segment_no,"
                  + "segment_started_at,status,stopped_by,tool_calls,unreviewed_requirements");
    }
  }

  /** Lifecycle, versions and scope (V45): the program makes a first version, and no more. */
  @Test
  void appRoleWritesNoStateOfAnAssessment() throws Exception {
    String columns =
        "SELECT coalesce(string_agg(attname, ',' ORDER BY attname), '') FROM pg_attribute"
            + " WHERE attrelid = ?::regclass AND attnum > 0 AND NOT attisdropped"
            + " AND has_column_privilege('psc_app', attrelid, attname, ?)";
    assertThat(Fixtures.text(columns, "psc.assessment", "INSERT"))
        .isEqualTo("created_by,environment_id,id,name,product_id,tenant_id");
    assertThat(Fixtures.text(columns, "psc.assessment_version", "INSERT"))
        .isEqualTo("assessment_id,created_by,id,pins,reason,rules_runtime_version,tenant_id");
    // Only for row locks; triggers refuse every change of an id.
    for (String table : List.of("psc.assessment", "psc.assessment_version", "psc.scope_decision")) {
      assertThat(Fixtures.text(columns, table, "UPDATE")).as(table).isEqualTo("id");
    }
    for (String table : List.of("psc.lifecycle_history", "psc.assessment_pack")) {
      assertThat(Fixtures.text(columns, table, "UPDATE")).as(table).isEmpty();
    }
    for (String table : List.of("psc.lifecycle_history", "psc.scope_decision")) {
      assertThat(Fixtures.text(columns, table, "INSERT")).as(table).isEmpty();
    }
    for (String table :
        List.of(
            "psc.assessment",
            "psc.assessment_version",
            "psc.assessment_pack",
            "psc.lifecycle_history",
            "psc.scope_decision",
            "psc.review_task")) {
      assertThat(
              Fixtures.text(
                  "SELECT has_table_privilege('psc_app', ?, 'DELETE, TRUNCATE')::text", table))
          .as(table)
          .isEqualTo("false");
    }
  }

  /** The evidence plan (V44): what the pack says is written once; nobody deletes an entry. */
  @Test
  void appRoleChangesOnlyWhatPeopleAndApplicabilitySayOfThePlan() throws Exception {
    String columns =
        "SELECT coalesce(string_agg(attname, ',' ORDER BY attname), '') FROM pg_attribute"
            + " WHERE attrelid = ?::regclass AND attnum > 0 AND NOT attisdropped"
            + " AND has_column_privilege('psc_app', attrelid, attname, ?)";
    assertThat(Fixtures.text(columns, "psc.evidence_plan_entry", "UPDATE"))
        .isEqualTo("owner_user_id,row_version,state,target_component,updated_at");
    assertThat(Fixtures.text(columns, "psc.evidence_plan_entry", "INSERT"))
        .isEqualTo(
            "coverage,definition_id,evidence_type,frequency,methods,ordinal,procedure_id,"
                + "requirement_id,review_required,reviewer_role,sources,standard,"
                + "target_component_types,tenant_id,validity_days,version_id");
    assertThat(Fixtures.text(columns, "psc.evidence_plan", "UPDATE")).isEmpty();
    assertThat(Fixtures.text(columns, "psc.evidence_plan", "INSERT"))
        .isEqualTo("tenant_id,version_id");
    for (String table : List.of("psc.evidence_plan", "psc.evidence_plan_entry")) {
      assertThat(
              Fixtures.text(
                  "SELECT has_table_privilege('psc_app', ?, 'DELETE, TRUNCATE')::text", table))
          .isEqualTo("false");
    }
  }

  /** Interviews, observations and drafts (V48): written once, never changed or deleted. */
  @Test
  void appRoleOnlyAddsFieldworkAndDrafts() throws Exception {
    for (String table :
        List.of(
            "psc.fieldwork_record",
            "psc.fieldwork_procedure",
            "psc.fieldwork_withdrawal",
            "psc.draft_document")) {
      assertThat(
              Fixtures.text(
                  "SELECT (has_any_column_privilege('psc_app', ?::regclass, 'UPDATE')"
                      + " OR has_table_privilege('psc_app', ?::regclass, 'DELETE, TRUNCATE'))::text",
                  table,
                  table))
          .as(table)
          .isEqualTo("false");
    }
    // The database stamps the time, so that it cannot be dated back.
    for (String table : List.of("psc.fieldwork_record", "psc.draft_document")) {
      assertThat(
              Fixtures.text(
                  "SELECT has_column_privilege('psc_app', ?::regclass, 'created_at', 'INSERT')::text",
                  table))
          .as(table)
          .isEqualTo("false");
    }
    assertThat(
            Fixtures.text(
                "SELECT has_column_privilege('psc_app', 'psc.fieldwork_withdrawal', 'withdrawn_at',"
                    + " 'INSERT')::text"))
        .isEqualTo("false");
  }

  /** FR-EVP-05: no function, view or policy of the database reads the drafts. */
  @Test
  void nothingInTheDatabaseReadsDrafts() throws Exception {
    assertThat(
            Fixtures.text(
                "SELECT coalesce(string_agg(name, ','), '') FROM ("
                    + " SELECT p.proname AS name FROM pg_proc p JOIN pg_namespace n"
                    + "   ON n.oid = p.pronamespace WHERE n.nspname = 'psc'"
                    + "   AND p.prosrc ~* 'draft_document'"
                    + " UNION ALL SELECT viewname FROM pg_views WHERE schemaname = 'psc'"
                    + "   AND definition ~* 'draft_document') AS readers"))
        .isEmpty();
  }

  /** The owner policies on agent_run (V15, widened by V20) are pinned to their exact text. */
  @Test
  void ownerPoliciesOnAgentRunsAreTheReviewedOnes() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT policyname, cmd, regexp_replace(coalesce(qual, ''), '\\s+', ' ', 'g'),"
                        + " regexp_replace(coalesce(with_check, ''), '\\s+', ' ', 'g')"
                        + " FROM pg_policies WHERE schemaname = 'psc' AND tablename = 'agent_run'"
                        + " AND 'psc_owner' = ANY (roles) ORDER BY policyname")) {
      List<String> policies = new ArrayList<>();
      while (rs.next()) {
        policies.add(
            rs.getString(1)
                + "|"
                + rs.getString(2)
                + "|"
                + rs.getString(3)
                + "|"
                + rs.getString(4));
      }
      assertThat(policies).hasSize(2);
      assertThat(policies.get(0))
          .startsWith("owner_fail_running_runs|UPDATE|")
          .contains("'segment_lost'")
          .contains("'failed'");
      assertThat(policies.get(1))
          .startsWith("owner_read_running_runs|SELECT|")
          .contains("'segment_lost'")
          .doesNotContain("cancelled");
    }
  }

  /** Pack data is platform data: readable by psc_app, never writable by it (ADR-0033 §5). */
  @Test
  void appRoleCannotWritePackTables() throws Exception {
    List<String> writable = new ArrayList<>();
    String[] tables = {
      "standard_source", "compliance_pack", "rules_runtime_version", "pack_version",
          "pack_artefact",
      "requirement", "testing_procedure", "rule_version", "pack_advisory", "pack_entitlement",
      "control_library_version", "control_mapping"
    };
    try (Connection c = Fixtures.superuser()) {
      for (String table : tables) {
        for (String privilege : new String[] {"INSERT", "UPDATE", "DELETE"}) {
          try (var s =
              c.prepareStatement(
                  "SELECT CASE WHEN ? = 'DELETE' THEN has_table_privilege('psc_app', ?, 'DELETE')"
                      + " ELSE has_any_column_privilege('psc_app', ?, ?) END")) {
            s.setString(1, privilege);
            s.setString(2, "psc." + table);
            s.setString(3, "psc." + table);
            s.setString(4, privilege);
            try (ResultSet rs = s.executeQuery()) {
              rs.next();
              if (rs.getBoolean(1)) {
                writable.add(table + " " + privilege);
              }
            }
          }
        }
      }
    }
    assertThat(writable).isEmpty();
  }

  /** The runtime role inherits no other role's privileges. */
  @Test
  void appRoleIsNotAMemberOfOtherRoles() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member"
                        + " WHERE r.rolname = 'psc_app'")) {
      rs.next();
      assertThat(rs.getLong(1)).isZero();
    }
  }

  /**
   * Tables that carry owner policies, so that every psc_owner definer can reach them. {@code
   * agent_run} also matches {@code agent_run_pending_cancel} (V16) as a prefix; the queue is listed
   * as well so that the guard does not rest on that.
   */
  private static final String OWNER_POLICY_TABLES =
      "(assessment|review_task|requirement_status|scope_decision|evidence_|agent_run"
          + "|agent_tool_call|verification_result|agent_run_pending_cancel|remediation|security_test_job)";

  /**
   * Owner policies on assessment, review, evidence and agent-run tables reach every psc_owner
   * definer (review 1.3 M4, re-review N6; evidence: 1.5b; agent runs: 1.5d): only the listed
   * functions may touch these tables, the cross-tenant ones are explicit, and every in-tenant one
   * binds the caller's tenant and filters every query on it.
   */
  @Test
  void definersTouchingAssessmentTablesAreKnownAndStayInTheCallersTenant() throws Exception {
    List<String> crossTenant =
        List.of(
            "create_advisory_review_tasks",
            "requeue_expired_review_tasks",
            // Gated admin advisory (ADR-0034 amendment 2): delegates to
            // create_advisory_review_tasks.
            "admin_pack_raise_advisory",
            // The pipeline's tenant lookup (ADR-0010 amendment 2): returns only the tenant id.
            "evidence_upload_tenant",
            // Ends running runs past their segment deadline (1.5d, V15): returns ids only.
            "expire_agent_runs",
            // Retry the cancels owed for expired runs (V16): identifiers in and out only.
            "claim_agent_run_cancels",
            "settle_agent_run_cancels",
            // Fails lost runs past 7 days or on a closed version (V20, ADR-0003 amendment 2).
            "end_lost_agent_runs",
            // Provenance facts for the read-only verifier (V24, gate 7): metadata only.
            "evidence_provenance_facts",
            // The sweep for stuck uploads (V25, ADR-0010 amendment 10): a trigger function; the
            // others return ids, quarantine keys or aggregates.
            // Collection jobs (V35): counts, a job id with its lease, and the tenant id for a held
            // job.
            "queue_due_collections",
            "claim_collection_job",
            "collection_job_tenant",
            "expire_collection_jobs",
            // Security tests (V38): the same, and the numbers of jobs that were stopped.
            "claim_test_job",
            "test_job_tenant",
            // Assessments Core leads (V50): a version id with its lease, and for the holder of the
            // lease the tenant and the person who switched it on.
            "claim_led_assessment",
            "led_assessment_person",
            "withdrawn_test_jobs",
            "expire_test_jobs",
            "owe_upload_cleanup",
            "fail_overdue_uploads",
            "claim_upload_cleanups",
            "complete_upload_cleanup",
            "evidence_cleanup_backlog",
            // Due dates (V32): writes identifiers of due items into their own tenant's outbox.
            "raise_due_reminders",
            // Evidence that never became searchable (V34): the same, for its own tenant's outbox.
            "announce_unindexed_evidence",
            // The daily look through every assessment (V39): the same.
            "announce_assessment_watch",
            // Only their words match (V40): the number of assessments of a person's own invitation,
            // and the operators' note about a qualification. Neither reads these tables.
            "my_guest_invitations",
            "admin_record_assessor_qualification");
    List<String> inTenant =
        List.of(
            "enumerate_requirement_status",
            "lock_requirement_status",
            "apply_requirement_transition",
            "record_requirement_acceptance",
            // V20 (ADR-0003 amendment 2): cancel upsert, stop check, back to lost after a resume.
            "queue_agent_run_cancel",
            "check_agent_run_stop",
            "return_agent_run_to_lost",
            // V45 (ADR-0025 amendment 8): lifecycle and scope of the caller's own assessment.
            "apply_lifecycle_transition",
            "create_next_assessment_version",
            "record_scope_decision",
            "decide_scope_decision");
    List<String> failures = new ArrayList<>();
    List<String> found = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT p.proname, p.prosrc FROM pg_proc p JOIN pg_namespace n"
                        + " ON n.oid = p.pronamespace WHERE n.nspname = 'psc' AND p.prosecdef"
                        + " AND p.prosrc ~ '"
                        + OWNER_POLICY_TABLES
                        + "'")) {
      while (rs.next()) {
        String name = rs.getString(1);
        // SQL comments may contain ';' and must not satisfy the check either.
        String body = rs.getString(2).replaceAll("--[^\\n]*", "");
        found.add(name);
        if (crossTenant.contains(name)) {
          continue;
        }
        if (!inTenant.contains(name)) {
          failures.add(name + ": not an approved definer for these tables");
          continue;
        }
        if (!body.contains(
            "v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid")) {
          failures.add(name + ": does not bind the caller's tenant");
        }
        // Every FROM/UPDATE/INTO on a tenant table is followed by a tenant filter.
        java.util.regex.Matcher m =
            java.util.regex.Pattern.compile(
                    "(FROM|UPDATE|JOIN)\\s+(requirement_status|status_proposal|assessment_pack"
                        + "|assessment_version|review_task|scope_decision|evidence_upload"
                        + "|evidence_record|evidence_version|evidence_mapping|agent_run"
                        + "|agent_tool_call|verification_result)\\b[^;]*?;",
                    java.util.regex.Pattern.DOTALL)
                .matcher(body);
        while (m.find()) {
          if (!m.group().contains("v_tenant")) {
            failures.add(name + ": unfiltered " + m.group(1) + " " + m.group(2));
          }
        }
      }
    }
    assertThat(found).containsAll(crossTenant).containsAll(inTenant);
    assertThat(failures).isEmpty();
  }

  /**
   * Owner policies on the domain-event tables (V21) reach every psc_owner definer: only the relay
   * and queue functions may mention them (security review L1: anywhere in the body,
   * schema-qualified or not). The V3/V5/V7 definers that write their own tenant's outbox event may
   * only insert into outbox_event; no definer that mentions these tables may run dynamic SQL.
   */
  @Test
  void definersMentioningEventTablesAreKnown() throws Exception {
    List<String> approved =
        List.of(
            "relay_outbox_claim",
            "relay_outbox_mark",
            "enqueue_event_messages",
            "receive_event_messages",
            "event_message_tenant",
            "record_consumed_event",
            "delete_event_message",
            "release_event_message",
            "return_event_messages",
            "dead_letter_event_message",
            "purge_event_tables",
            "event_backlog");
    // Read-only definers among them: aggregates out, nothing written (V23).
    List<String> readOnly = List.of("event_backlog");
    java.util.regex.Pattern tables =
        java.util.regex.Pattern.compile(
            "\\b(psc\\.)?(outbox_event|event_message|consumed_event)\\b");
    java.util.regex.Pattern outboxInsert =
        java.util.regex.Pattern.compile("INSERT\\s+INTO\\s+(psc\\.)?outbox_event\\s*\\(");
    List<String> failures = new ArrayList<>();
    List<String> found = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT p.proname, p.prosrc FROM pg_proc p JOIN pg_namespace n"
                        + " ON n.oid = p.pronamespace WHERE n.nspname = 'psc' AND p.prosecdef")) {
      while (rs.next()) {
        String name = rs.getString(1);
        String body = rs.getString(2).replaceAll("--[^\\n]*", "");
        if (!tables.matcher(body).find()) {
          continue;
        }
        if (java.util.regex.Pattern.compile(
                "\\bEXECUTE\\b", java.util.regex.Pattern.CASE_INSENSITIVE)
            .matcher(body)
            .find()) {
          failures.add(name + ": dynamic SQL in a definer that mentions the event tables");
        }
        if (approved.contains(name)) {
          found.add(name);
          if (readOnly.contains(name)
              && java.util.regex.Pattern.compile(
                      "\\b(INSERT|UPDATE|DELETE|MERGE|TRUNCATE)\\b",
                      java.util.regex.Pattern.CASE_INSENSITIVE)
                  .matcher(body)
                  .find()) {
            failures.add(name + ": a read-only definer writes");
          }
          continue;
        }
        String rest = outboxInsert.matcher(body).replaceAll("");
        if (tables.matcher(rest).find()) {
          failures.add(name + ": reads or changes the event tables");
        }
        // Each outbox insert writes a new row only: no read-back, no update of an existing one.
        java.util.regex.Matcher insert = outboxInsert.matcher(body);
        while (insert.find()) {
          int end = body.indexOf(';', insert.start());
          String statement = body.substring(insert.start(), end < 0 ? body.length() : end);
          if (statement.matches("(?is).*\\b(DO\\s+UPDATE|RETURNING)\\b.*")) {
            failures.add(name + ": outbox insert reads back or updates");
          }
        }
      }
    }
    assertThat(found).containsExactlyInAnyOrderElementsOf(approved);
    assertThat(failures).isEmpty();
  }

  /**
   * The backlog definer (V23) returns aggregates only, is read-only and pins its search path
   * (review of V23, L7): a later identifier or type column fails here.
   */
  @Test
  void theBacklogDefinerReturnsAggregatesOnly() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT pg_get_function_result(p.oid), p.provolatile, p.proconfig::text"
                        + " FROM pg_proc p WHERE p.oid = 'psc.event_backlog()'::regprocedure")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1))
          .isEqualTo(
              "TABLE(kind text, queue text, items bigint, oldest_age_seconds double precision)");
      assertThat(rs.getString(2)).isEqualTo("s");
      assertThat(rs.getString(3)).isEqualTo("{\"search_path=psc, pg_temp\"}");
    }
  }

  /**
   * The provenance check (V24, gate 7; review of V24, findings 1, 2 and 6): the facts definer is
   * owned by the NOLOGIN reader, which holds exactly the listed evidence columns (no object key or
   * file name) and nothing else; only the verifier login may execute it, and the verifier holds no
   * table privilege and no membership. ADR-0017's verifier role is not involved.
   */
  @Test
  void theProvenanceCheckRunsUnderItsOwnRoles() throws Exception {
    String fn = "psc.evidence_provenance_facts(uuid, integer)";
    try (Connection c = Fixtures.superuser()) {
      try (var s =
          c.prepareStatement(
              "SELECT pg_get_function_result(p.oid), p.prosrc, p.proconfig::text,"
                  + " pg_get_userbyid(p.proowner), p.prosecdef"
                  + " FROM pg_proc p WHERE p.oid = ?::regprocedure")) {
        s.setString(1, fn);
        try (ResultSet rs = s.executeQuery()) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getString(1))
              .isEqualTo(
                  "TABLE(version_id uuid, tenant_id uuid, evidence_id uuid, version_no integer,"
                      + " integrity_sha256 text, classification text, trust_level text,"
                      + " collection_method text, collected_by uuid, provenance jsonb,"
                      + " upload_id uuid, upload_same_tenant boolean, upload_stage text,"
                      + " upload_evidence_id uuid, upload_received_sha256 text,"
                      + " upload_scanner_version text, upload_parser_version text,"
                      + " upload_dlp_ruleset_version text, mappings bigint)");
          String body = rs.getString(2).replaceAll("--[^\\n]*", "");
          assertThat(body)
              .doesNotContainPattern(
                  "(?i)\\b(INSERT|UPDATE|DELETE|MERGE|TRUNCATE|EXECUTE|set_config)\\b")
              // An allow-list: the provenance object itself is never returned whole.
              .doesNotContainPattern("v\\.provenance\\s*,")
              .doesNotContain("sourceResource")
              .doesNotContain("categories");
          assertThat(rs.getString(3)).isEqualTo("{\"search_path=psc, pg_temp\"}");
          assertThat(rs.getString(4)).isEqualTo("psc_provenance_reader");
          assertThat(rs.getBoolean(5)).isTrue();
        }
      }
      List<String> executors = new ArrayList<>();
      try (var s =
          c.prepareStatement(
              "SELECT r.rolname FROM pg_roles r WHERE r.rolname LIKE 'psc%'"
                  + " AND has_function_privilege(r.oid, ?::regprocedure, 'EXECUTE')"
                  + " AND r.rolname <> 'psc_provenance_reader'")) {
        s.setString(1, fn);
        try (ResultSet rs = s.executeQuery()) {
          while (rs.next()) {
            executors.add(rs.getString(1));
          }
        }
      }
      // psc_owner is a member of the reader only to hand the function over, without inheriting
      // its privileges, so the verifier alone may execute (review of V24, N2).
      assertThat(executors).containsExactly("psc_provenance_verifier");
      List<String> columns = new ArrayList<>();
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT table_name || '.' || column_name FROM information_schema.column_privileges"
                      + " WHERE grantee = 'psc_provenance_reader' AND privilege_type = 'SELECT'"
                      + " ORDER BY 1")) {
        while (rs.next()) {
          columns.add(rs.getString(1));
        }
      }
      assertThat(columns)
          .containsExactlyInAnyOrder(
              "evidence_mapping.evidence_version_id",
              "evidence_mapping.tenant_id",
              "evidence_upload.dlp_ruleset_version",
              "evidence_upload.evidence_id",
              "evidence_upload.id",
              "evidence_upload.parser_version",
              "evidence_upload.received_sha256",
              "evidence_upload.scanner_version",
              "evidence_upload.stage",
              "evidence_upload.tenant_id",
              "evidence_version.classification",
              "evidence_version.collected_by",
              "evidence_version.collection_method",
              "evidence_version.evidence_id",
              "evidence_version.id",
              "evidence_version.integrity_sha256",
              "evidence_version.provenance",
              "evidence_version.tenant_id",
              "evidence_version.trust_level",
              "evidence_version.upload_id",
              "evidence_version.version_no");
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT"
                      + " (SELECT count(*) FROM information_schema.table_privileges"
                      + " WHERE grantee IN ('psc_provenance_reader', 'psc_provenance_verifier')),"
                      + " (SELECT count(*) FROM information_schema.column_privileges"
                      + " WHERE grantee = 'psc_provenance_verifier'),"
                      + " (SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member"
                      + " WHERE r.rolname IN ('psc_provenance_reader', 'psc_provenance_verifier')),"
                      + " (SELECT string_agg(r.rolname, ',' ORDER BY r.rolname) FROM pg_auth_members"
                      + " m JOIN pg_roles g ON g.oid = m.roleid JOIN pg_roles r ON r.oid = m.member"
                      + " WHERE g.rolname = 'psc_provenance_reader'),"
                      + " (SELECT rolcanlogin OR rolsuper OR rolbypassrls OR rolcreaterole"
                      + " FROM pg_roles WHERE rolname = 'psc_provenance_reader'),"
                      + " (SELECT rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb"
                      + " FROM pg_roles WHERE rolname = 'psc_provenance_verifier'),"
                      + " (SELECT string_agg(tablename || ':' || cmd || ':' || qual, ';'"
                      + " ORDER BY tablename) FROM pg_policies"
                      + " WHERE 'psc_provenance_reader' = ANY (roles))")) {
        rs.next();
        assertThat(rs.getLong(1)).as("table privileges of the provenance roles").isZero();
        assertThat(rs.getLong(2)).as("column privileges of the verifier").isZero();
        assertThat(rs.getLong(3)).as("memberships held by the provenance roles").isZero();
        assertThat(rs.getString(4)).as("members of the reader").isEqualTo("psc_owner");
        assertThat(rs.getBoolean(5)).as("reader attributes").isFalse();
        assertThat(rs.getBoolean(6)).as("verifier attributes").isFalse();
        assertThat(rs.getString(7))
            .isEqualTo(
                "evidence_mapping:SELECT:true;evidence_upload:SELECT:true;"
                    + "evidence_version:SELECT:true");
      }
      // psc_owner may hand the function over but does not inherit the reader's policies (the gate
      // test shows it reads no evidence row with no tenant bound).
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT m.inherit_option, m.set_option FROM pg_auth_members m"
                      + " JOIN pg_roles g ON g.oid = m.roleid JOIN pg_roles r ON r.oid = m.member"
                      + " WHERE g.rolname = 'psc_provenance_reader' AND r.rolname = 'psc_owner'")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getBoolean(1)).as("psc_owner inherits the reader").isFalse();
        assertThat(rs.getBoolean(2)).isTrue();
      }
    }
  }

  /** The ledger definer binds the caller's tenant (security review M1). */
  @Test
  void theLedgerDefinerBindsTheCallersTenant() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT p.prosrc FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                        + " WHERE n.nspname = 'psc' AND p.proname = 'record_consumed_event'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1))
          .contains("v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid")
          .contains("m.tenant_id = v_tenant");
    }
  }

  /**
   * The relay and queue definers run as psc_events only (V22; review of V21, M2): psc_app keeps the
   * consumers' ledger definer alone, and psc_events holds no table privilege and no role.
   */
  @Test
  void onlyTheEventsRoleRunsTheRelayAndQueueFunctions() throws Exception {
    List<String> queueFunctions =
        List.of(
            "relay_outbox_claim(integer, integer)",
            "relay_outbox_mark(uuid[])",
            "enqueue_event_messages(text, uuid[])",
            "receive_event_messages(text, integer, integer)",
            "event_message_tenant(text, uuid, uuid)",
            "delete_event_message(text, uuid, uuid)",
            "release_event_message(text, uuid, uuid, integer)",
            "return_event_messages(text, uuid[], uuid[])",
            "dead_letter_event_message(text, uuid, uuid, text)",
            "purge_event_tables(integer)",
            "event_backlog()");
    List<String> failures = new ArrayList<>();
    try (Connection c = Fixtures.superuser()) {
      for (String fn : queueFunctions) {
        try (var s =
            c.prepareStatement(
                "SELECT has_function_privilege('psc_app', ?, 'EXECUTE'),"
                    + " has_function_privilege('psc_events', ?, 'EXECUTE')")) {
          s.setString(1, "psc." + fn);
          s.setString(2, "psc." + fn);
          try (ResultSet rs = s.executeQuery()) {
            rs.next();
            if (rs.getBoolean(1)) {
              failures.add("psc_app may execute " + fn);
            }
            if (!rs.getBoolean(2)) {
              failures.add("psc_events may not execute " + fn);
            }
          }
        }
      }
      // By name, every signature (review L4): no overload of these functions is psc_app's.
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT p.oid::regprocedure::text FROM pg_proc p JOIN pg_namespace n"
                      + " ON n.oid = p.pronamespace WHERE n.nspname = 'psc'"
                      + " AND p.proname IN ('relay_outbox_claim', 'relay_outbox_mark',"
                      + " 'enqueue_event_messages', 'receive_event_messages', 'event_message_tenant',"
                      + " 'delete_event_message', 'release_event_message', 'return_event_messages',"
                      + " 'dead_letter_event_message', 'purge_event_tables', 'event_backlog')"
                      + " AND has_function_privilege('psc_app', p.oid, 'EXECUTE')")) {
        while (rs.next()) {
          failures.add("psc_app may execute " + rs.getString(1));
        }
      }
      // psc_events may execute exactly these definers and nothing else of the schema (review L4).
      List<String> eventsMay = new ArrayList<>();
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                      + " WHERE n.nspname = 'psc' AND p.prokind = 'f'"
                      + " AND p.prorettype <> 'trigger'::regtype"
                      + " AND has_function_privilege('psc_events', p.oid, 'EXECUTE')")) {
        while (rs.next()) {
          eventsMay.add(rs.getString(1));
        }
      }
      assertThat(eventsMay)
          .as("functions psc_events may execute")
          .containsExactlyInAnyOrderElementsOf(
              queueFunctions.stream().map(f -> f.substring(0, f.indexOf('('))).toList());
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT has_function_privilege('psc_app',"
                      + " 'psc.record_consumed_event(text, uuid, uuid)', 'EXECUTE'),"
                      + " has_function_privilege('psc_events',"
                      + " 'psc.record_consumed_event(text, uuid, uuid)', 'EXECUTE'),"
                      + " (SELECT count(*) FROM information_schema.table_privileges"
                      + " WHERE grantee = 'psc_events'),"
                      + " (SELECT count(*) FROM information_schema.column_privileges"
                      + " WHERE grantee = 'psc_events'),"
                      + " (SELECT count(*) FROM pg_auth_members m JOIN pg_roles r"
                      + " ON r.oid = m.member WHERE r.rolname = 'psc_events'),"
                      + " (SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolbypassrls"
                      + " FROM pg_roles WHERE rolname = 'psc_events')")) {
        rs.next();
        if (!rs.getBoolean(1)) {
          failures.add("psc_app may not execute record_consumed_event");
        }
        if (rs.getBoolean(2)) {
          failures.add("psc_events may execute record_consumed_event");
        }
        if (rs.getLong(3) + rs.getLong(4) > 0) {
          failures.add("psc_events holds table or column privileges");
        }
        if (rs.getLong(5) > 0) {
          failures.add("psc_events is a member of another role");
        }
        if (rs.getBoolean(6)) {
          failures.add("psc_events has an elevated role attribute");
        }
      }
    }
    assertThat(failures).isEmpty();
  }

  /** psc_app reaches the queue only through the definers, and outbox rows only by inserting. */
  @Test
  void appRoleHasNoDirectQueueOrOutboxReadAccess() throws Exception {
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT has_any_column_privilege('psc_app', 'psc.event_message', 'SELECT'),"
                        + " has_any_column_privilege('psc_app', 'psc.event_message', 'INSERT'),"
                        + " has_any_column_privilege('psc_app', 'psc.event_message', 'UPDATE'),"
                        + " has_table_privilege('psc_app', 'psc.event_message', 'DELETE'),"
                        + " has_any_column_privilege('psc_app', 'psc.outbox_event', 'SELECT'),"
                        + " has_any_column_privilege('psc_app', 'psc.outbox_event', 'UPDATE'),"
                        + " has_table_privilege('psc_app', 'psc.outbox_event', 'DELETE'),"
                        + " has_any_column_privilege('psc_app', 'psc.consumed_event', 'UPDATE'),"
                        + " has_table_privilege('psc_app', 'psc.consumed_event', 'DELETE'),"
                        + " has_any_column_privilege('psc_app', 'psc.consumed_event', 'INSERT')")) {
      rs.next();
      for (int i = 1; i <= 10; i++) {
        assertThat(rs.getBoolean(i)).as("privilege %d", i).isFalse();
      }
    }
  }

  /**
   * A definer that calls an ordinary (security invoker) function runs it as psc_owner, so the owner
   * policies reach that helper too, and the definer check above cannot see it in the definer's own
   * source (security re-review 1.5d). Callable non-definer functions that read these tables must
   * therefore be listed here and reviewed like a definer. Trigger functions are not callable and
   * are left out.
   */
  @Test
  void noUnreviewedInvokerFunctionReadsOwnerPolicyTables() throws Exception {
    // evidence_basis (V36): every table it reads is limited to the tenant it is given, which its
    // callers, two triggers and Core's queries, take from the row they work on (review of M6).
    // took_part_in_test (V38): the same, for the tenant of the row its triggers work on.
    // assessments_linked, contributed_evidence, controls_connect, evidence_counts_for (V39): the
    // same; no definer calls them. contributed_to_version, finding_stated_by_person,
    // is_outside_assessor, undecided_requirements (V40): the same. lifecycle_edge and
    // lifecycle_conditions (V45 to V47) read no table; words in them have the name of one.
    // lifecycle_condition_holds (V45 to V47) is limited to the tenant its one caller gives it.
    // may_go_to_monitoring, profile_answer, profile_round, review_fits, scope_approval_stands,
    // scope_review_fits, concluded_on_replaced_evidence, confirmations_outdated,
    // rests_on_lost_evidence (V45), scope_evidence_counts (V46): limited to the tenant they are
    // given, which a definer, a trigger and Core take from the row they work on.
    List<String> approved =
        List.of(
            "assessments_linked",
            "concluded_on_replaced_evidence",
            "confirmations_outdated",
            "contributed_evidence",
            "contributed_to_version",
            "controls_connect",
            "evidence_basis",
            "evidence_counts_for",
            "finding_stated_by_person",
            "is_outside_assessor",
            "lifecycle_condition_holds",
            "lifecycle_condition_holds_v45",
            "lifecycle_condition_holds_v46",
            "lifecycle_conditions",
            "lifecycle_conditions_v45",
            "lifecycle_conditions_v46",
            "lifecycle_edge",
            "may_go_to_monitoring",
            "profile_answer",
            "profile_round",
            "rests_on_lost_evidence",
            "review_fits",
            "scope_approval_stands",
            "scope_evidence_counts",
            "scope_review_fits",
            "took_part_in_test",
            "undecided_requirements");
    List<String> found = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT p.proname FROM pg_proc p JOIN pg_namespace n"
                        + " ON n.oid = p.pronamespace WHERE n.nspname = 'psc' AND NOT p.prosecdef"
                        + " AND p.prokind = 'f' AND p.prorettype <> 'trigger'::regtype"
                        + " AND p.prosrc ~ '"
                        + OWNER_POLICY_TABLES
                        + "' ORDER BY 1")) {
      while (rs.next()) {
        found.add(rs.getString(1));
      }
    }
    assertThat(found).isSubsetOf(approved);
  }
}
