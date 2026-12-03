package com.psc.core.packregistry;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Containers;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The database gate on admin pack writes (ADR-0034 amendment 2, review 1.3c M6 follow-up): {@code
 * psc_admin} cannot write pack tables directly, and each gated function writes only under a write
 * grant of the current transaction, of the right kind, for the pack and version it names.
 */
class PackWriteGateTest extends IntegrationTest {

  private static final String SHA = "a".repeat(64);

  private String pack;
  private UUID requester;
  private UUID decider;

  @BeforeEach
  void setUp() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    pack = "gate-pack-" + suffix;
    requester = operator("gate-requester-" + suffix, "active", "pack_operator");
    decider = operator("gate-decider-" + suffix, "active", "pack_operator");
  }

  /** A synthetic operator with one active key, inserted as superuser. */
  private static UUID operator(String subject, String status, String role) {
    UUID id = UUID.randomUUID();
    Fixtures.exec(
        "INSERT INTO psc.platform_operator (id, issuer, subject, status, approved_roles)"
            + " VALUES (?, 'https://workforce.example.test', ?, ?, ARRAY[?])",
        id,
        subject,
        status,
        role);
    Fixtures.exec(
        "INSERT INTO psc.operator_webauthn_credential (id, operator_id, credential_id,"
            + " attested_credential_data, uv_initialized) VALUES (?, ?, ?, ?, true)",
        UUID.randomUUID(),
        id,
        UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        new byte[] {1});
    return id;
  }

  private UUID request(String kind, String packId) {
    UUID id = UUID.randomUUID();
    Fixtures.exec(
        "INSERT INTO psc.admin_request (id, kind, payload, payload_sha256, requested_by, idem_key,"
            + " expires_at) VALUES (?, ?, CAST(? AS jsonb), ?, ?, ?, now() + interval '1 hour')",
        id,
        kind,
        "{\"packId\":\""
            + packId
            + "\",\"packVersion\":\"1.0.0\",\"bundleSha256\":\""
            + SHA
            + "\"}",
        SHA,
        requester,
        UUID.randomUUID());
    return id;
  }

  private static Connection admin() throws SQLException {
    Connection c = DriverManager.getConnection(Containers.jdbcUrl(), "psc_admin", ADMIN_PASSWORD);
    c.setAutoCommit(false);
    return c;
  }

  private static void run(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        s.setObject(i + 1, args[i]);
      }
      s.execute();
    }
  }

  /** Runs the statement under a savepoint and returns its error, or null when it succeeded. */
  private static SQLException refusal(Connection c, String sql, Object... args)
      throws SQLException {
    Savepoint sp = c.setSavepoint();
    try {
      run(c, sql, args);
      c.releaseSavepoint(sp);
      return null;
    } catch (SQLException e) {
      c.rollback(sp);
      return e;
    }
  }

  private static void assertNotGranted(SQLException e) {
    assertThat((Throwable) e).isNotNull();
    assertThat(e.getMessage()).contains("psc:pack_write_not_granted");
  }

  @Test
  void adminCannotWritePackTablesDirectly() throws Exception {
    try (Connection c = admin()) {
      for (String sql :
          java.util.List.of(
              "INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES ('gate-direct', 's', 'n')",
              "UPDATE pack_version SET state = 'withdrawn' WHERE false",
              "INSERT INTO standard_source (register_entry_id, standard_id, name, status)"
                  + " VALUES ('gate', 's', 'n', 'available')",
              "DELETE FROM pack_entitlement WHERE false",
              "INSERT INTO pack_advisory (id, pack_version_id, severity, description, raised_by)"
                  + " VALUES (gen_random_uuid(), gen_random_uuid(), 'low', 'd', 'x')",
              "SELECT create_advisory_review_tasks(gen_random_uuid())")) {
        SQLException e = refusal(c, sql);
        assertThat((Throwable) e).as(sql).isNotNull();
        assertThat(e.getSQLState()).as(sql).isEqualTo("42501");
      }
      c.rollback();
    }
  }

  @Test
  void gatedWritesNeedAGrantOfThisTransaction() throws Exception {
    try (Connection c = admin()) {
      assertNotGranted(refusal(c, "SELECT admin_pack_ensure_pack(?, 's', 'n')", pack));
      assertNotGranted(
          refusal(c, "SELECT admin_pack_upsert_source('gate', 's', 'n', 'available', null)"));
      assertNotGranted(refusal(c, "SELECT admin_pack_revoke(gen_random_uuid(), ?)", pack));
      c.rollback();
    }
  }

  @Test
  void anInstallGrantAllowsOnlyItsPackVersionAndDigest() throws Exception {
    UUID req = request("pack_install", pack);
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_write(?, 'pack_install', ?, 'ok')", req, decider);
      assertNotGranted(refusal(c, "SELECT admin_pack_ensure_pack('gate-other', 's', 'n')"));
      assertThat((Throwable) refusal(c, "SELECT admin_pack_ensure_pack(?, 's', 'n')", pack))
          .isNull();
      String insert =
          "SELECT admin_pack_insert_version(?, ?, ?, '4.0.1', ?, 'k', 's', '{}'::jsonb, '1', '1')";
      assertNotGranted(refusal(c, insert, UUID.randomUUID(), pack, "1.0.0", "b".repeat(64)));
      assertNotGranted(refusal(c, insert, UUID.randomUUID(), pack, "2.0.0", SHA));
      // Rows for a version the grant did not install.
      assertNotGranted(
          refusal(
              c,
              "SELECT admin_pack_insert_artefact(gen_random_uuid(), 'x.json', 'k', '{}'::jsonb)"));
      // Not a lifecycle grant, not an entitlement grant.
      assertNotGranted(refusal(c, "SELECT admin_pack_withdraw(gen_random_uuid())"));
      assertNotGranted(refusal(c, "SELECT admin_pack_entitle(gen_random_uuid(), ?)", pack));
      c.rollback();
    }
    // The rollback took the grant with it; the request is still pending, and a grant from another
    // transaction does not carry over.
    assertThat(Fixtures.text("SELECT status FROM psc.admin_request WHERE id = ?", req))
        .isEqualTo("pending");
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_write(?, 'pack_install', ?, 'ok')", req, decider);
      c.commit();
    }
    try (Connection c = admin()) {
      assertNotGranted(refusal(c, "SELECT admin_pack_ensure_pack(?, 's', 'n')", pack));
      // One grant per request.
      SQLException again =
          refusal(c, "SELECT admin_begin_pack_write(?, 'pack_install', ?, 'ok')", req, decider);
      assertThat((Throwable) again).isNotNull();
      assertThat(again.getSQLState()).isEqualTo("23505");
      c.rollback();
    }
  }

  @Test
  void aGrantNeedsADifferentActivePackOperatorAndTheRightKind() throws Exception {
    UUID req = request("pack_install", pack);
    UUID tenantOperator =
        operator(
            "gate-tenant-" + UUID.randomUUID().toString().substring(0, 8),
            "active",
            "tenant_operator");
    UUID pending =
        operator(
            "gate-pending-" + UUID.randomUUID().toString().substring(0, 8),
            "pending",
            "pack_operator");
    try (Connection c = admin()) {
      String begin = "SELECT admin_begin_pack_write(?, ?, ?, null)";
      assertThat(refusal(c, begin, req, "pack_install", requester).getMessage())
          .contains("psc:admin_request_not_pending");
      assertThat(refusal(c, begin, req, "pack_withdraw", decider).getMessage())
          .contains("psc:admin_request_not_pending");
      assertThat(refusal(c, begin, req, "tenant_provision", decider).getMessage())
          .contains("psc:invalid_pack_write");
      assertThat(refusal(c, begin, req, "pack_install", tenantOperator).getMessage())
          .contains("psc:admin_operator_not_allowed");
      assertThat(refusal(c, begin, req, "pack_install", pending).getMessage())
          .contains("psc:admin_operator_not_allowed");
      String action = "SELECT admin_begin_pack_action(?, 'entitlePack', ?, null)";
      assertThat(refusal(c, action, tenantOperator, pack).getMessage())
          .contains("psc:admin_operator_not_allowed");
      c.rollback();
    }
  }

  @Test
  void aSingleOperatorGrantIsBoundToItsActionAndPack() throws Exception {
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_action(?, 'revokePackEntitlement', ?, null)", decider, pack);
      assertNotGranted(refusal(c, "SELECT admin_pack_revoke(gen_random_uuid(), 'gate-other')"));
      assertThat((Throwable) refusal(c, "SELECT admin_pack_revoke(gen_random_uuid(), ?)", pack))
          .isNull();
      assertNotGranted(refusal(c, "SELECT admin_pack_entitle(gen_random_uuid(), ?)", pack));
      assertNotGranted(
          refusal(c, "SELECT admin_pack_upsert_source('gate', 's', 'n', 'available', null)"));
      c.rollback();
    }
  }

  private static String query(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        s.setObject(i + 1, args[i]);
      }
      try (java.sql.ResultSet rs = s.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  @Test
  void theCompletingWriteClosesTheRequestForTheGrantsDeciderAndTheGrantIsAudited()
      throws Exception {
    UUID req = request("pack_install", pack);
    UUID version = UUID.randomUUID();
    try (Connection c = admin()) {
      run(
          c,
          "SELECT admin_begin_pack_write(?, 'pack_install', ?, 'approved by test')",
          req,
          decider);
      run(c, "SELECT admin_pack_ensure_pack(?, 's', 'n')", pack);
      run(
          c,
          "SELECT admin_pack_insert_version(?, ?, '1.0.0', '4.0.1', ?, 'k', 's', '{}'::jsonb, '1',"
              + " '1')",
          version,
          pack,
          SHA);
      assertThat(
              query(
                  c,
                  "SELECT status || '|' || decided_by || '|' || rationale || '|'"
                      + " || (result ->> 'packVersionId') FROM admin_request WHERE id = ?",
                  req))
          .isEqualTo("approved|" + decider + "|approved by test|" + version);
      // Attribution from the request and the grant, not from the caller.
      assertThat(query(c, "SELECT installed_by FROM pack_version WHERE id = ?", version))
          .isEqualTo(requester + "," + decider);
      c.rollback();
    }
    // The grant's audit row is written by the owner function in the same transaction: rolled back
    // with it here; committed with any grant that is used.
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_action(?, 'syncSourceRegister', null, null)", decider);
      c.commit();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'packWriteGranted'"
                    + " AND details ->> 'operator' = ? AND details ->> 'kind' = 'syncSourceRegister'",
                decider.toString()))
        .isEqualTo(1);
  }

  @Test
  void oneGrantPerTransaction() throws Exception {
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_action(?, 'entitlePack', ?, null)", decider, pack);
      SQLException second =
          refusal(
              c,
              "SELECT admin_begin_pack_action(?, 'revokePackEntitlement', ?, null)",
              decider,
              pack);
      assertThat((Throwable) second).isNotNull();
      assertThat(second.getSQLState()).isEqualTo("23505");
      c.rollback();
    }
  }

  @Test
  void aWithdrawalGrantOnlyWithdrawsItsVersionUnderAdvisory() throws Exception {
    UUID req = request("pack_withdraw", pack);
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_write(?, 'pack_withdraw', ?, null)", req, decider);
      // A version of another pack, or no version at all, is not granted.
      assertNotGranted(refusal(c, "SELECT admin_pack_withdraw(gen_random_uuid())"));
      assertNotGranted(
          refusal(c, "SELECT admin_pack_raise_advisory(gen_random_uuid(), 'low', 'd', null)"));
      assertNotGranted(refusal(c, "SELECT admin_pack_supersede(?)", pack));
      c.rollback();
    }
  }

  @Test
  void eachEntitlementChangeIsAuditedPerTenant() throws Exception {
    Fixtures.Tenant tenant = Fixtures.tenant("gate-" + pack);
    Fixtures.exec(
        "INSERT INTO psc.compliance_pack (pack_id, standard_id, name) VALUES (?, 's', 'n')", pack);
    for (int i = 0; i < 2; i++) {
      // The second entitlement changes nothing and writes no audit row.
      try (Connection c = admin()) {
        run(c, "SELECT admin_begin_pack_action(?, 'entitlePack', ?, null)", decider, pack);
        run(c, "SELECT admin_pack_entitle(?, ?)", tenant.id(), pack);
        c.commit();
      }
    }
    assertThat(audits("packEntitlementGranted", "tenantId", tenant.id().toString())).isEqualTo(1);
    assertThat(
            Fixtures.text(
                "SELECT granted_by FROM psc.pack_entitlement WHERE tenant_id = ? AND pack_id = ?",
                tenant.id(),
                pack))
        .isEqualTo(decider.toString());
    try (Connection c = admin()) {
      run(c, "SELECT admin_begin_pack_action(?, 'revokePackEntitlement', ?, null)", decider, pack);
      run(c, "SELECT admin_pack_revoke(?, ?)", tenant.id(), pack);
      c.commit();
    }
    assertThat(audits("packEntitlementRevoked", "tenantId", tenant.id().toString())).isEqualTo(1);
  }

  private long audits(String action, String key, String value) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.platform_audit_event WHERE action = ? AND details ->> ? = ?"
            + " AND details ->> 'operator' = ?",
        action,
        key,
        value,
        decider.toString());
  }

  @Test
  void sourceRegisterChangesAreAuditedWithTheirValues() throws Exception {
    String entry = "gate-src-" + pack;
    String upsert = "SELECT admin_pack_upsert_source(?, ?, 'Gate source', 'available', null)";
    for (String standard : java.util.List.of("std-a", "std-a", "std-b")) {
      try (Connection c = admin()) {
        run(c, "SELECT admin_begin_pack_action(?, 'syncSourceRegister', null, null)", decider);
        run(c, upsert, entry, standard);
        c.commit();
      }
    }
    // Created, unchanged (no row), re-pointed to another standard.
    assertThat(audits("sourceEntryChanged", "registerEntryId", entry)).isEqualTo(2);
    assertThat(
            Fixtures.text(
                "SELECT details -> 'from' ->> 'standardId' FROM psc.platform_audit_event"
                    + " WHERE action = 'sourceEntryChanged' AND details ->> 'registerEntryId' = ?"
                    + " AND details -> 'from' IS NOT NULL",
                entry))
        .isEqualTo("std-a");
  }
}
