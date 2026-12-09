package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.identityaccess.internal.persistence.StepUpStore.Challenge;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.psc.core.shared.persistence.AdminDatabase;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Platform operators, their passkeys and step-up challenges (ADR-0034 §3–4), reached only through
 * the {@code psc_admin} role. Every method runs in its own admin transaction, so a consumed
 * challenge stays consumed even if the operation then fails.
 */
@Component
public class OperatorStore {

  /** An operator row. */
  public record Operator(UUID id, String issuer, String subject, String email, String status) {}

  private static final String CREDENTIAL_COLUMNS =
      "SELECT id, credential_id, attested_credential_data, sign_count, uv_initialized,"
          + " backup_eligible, backup_state, aaguid, transports, label, status, created_at,"
          + " last_used_at FROM operator_webauthn_credential";

  private final AdminDatabase db;

  OperatorStore(AdminDatabase db) {
    this.db = db;
  }

  /** Runs {@code work} in one admin transaction (the store's calls inside it join it). */
  public <T> T atomically(java.util.function.Supplier<T> work) {
    return db.inTransaction(j -> work.get());
  }

  /** Creates or refreshes the operator row for a workforce identity; returns its id. */
  public UUID upsert(String issuer, String subject, String email) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "INSERT INTO platform_operator (id, issuer, subject, email) VALUES (:id, :i, :s, :e)"
                    + " ON CONFLICT (issuer, subject) DO UPDATE SET email = EXCLUDED.email,"
                    + " last_seen = now() RETURNING id")
            .param("id", UUID.randomUUID())
            .param("i", issuer)
            .param("s", subject)
            .param("e", email)
            .query(UUID.class)
            .single());
  }

  /** Status, approved roles and status generation of an operator (re-review N-M1). */
  public record State(String status, java.util.Set<String> approvedRoles, long generation) {}

  /** The operator's state, if it exists. */
  public Optional<State> state(UUID id) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT status, approved_roles, status_generation FROM platform_operator"
                    + " WHERE id = :id")
            .param("id", id)
            .query((rs, n) ->
                new State(
                    rs.getString(1),
                    java.util.Set.of((String[]) rs.getArray(2).getArray()),
                    rs.getLong(3)))
            .optional());
  }

  /** The operator's status ({@code pending}, {@code active}, {@code disabled}), if it exists. */
  public Optional<String> status(UUID id) {
    return state(id).map(State::status);
  }

  /** Locks the operator row for the rest of the admin transaction. */
  public void lock(UUID id) {
    db.inTransaction(jdbc ->
        jdbc.sql("SELECT 1 FROM platform_operator WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(Integer.class)
            .optional());
  }

  /**
   * True when the operator may act with the role now: active, role approved, an active key (row
   * locked for share until the admin transaction ends; re-review N-L3).
   */
  public boolean mayAct(UUID id, String role) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT 1 FROM platform_operator o WHERE o.id = :id AND o.status = 'active'"
                    + " AND :r = ANY(o.approved_roles) AND EXISTS (SELECT 1 FROM"
                    + " operator_webauthn_credential c WHERE c.operator_id = o.id"
                    + " AND c.status = 'active') FOR SHARE OF o")
            .param("id", id)
            .param("r", role)
            .query(Integer.class)
            .optional()
            .isPresent());
  }

  /** Moves the operator to {@code to} when its status is one of {@code from}; true if it did. */
  public boolean setStatus(UUID id, List<String> from, String to) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                    "UPDATE platform_operator SET status = :to, status_changed_at = now()"
                        + " WHERE id = :id AND status = ANY(CAST(:from AS text[]))")
                .param("id", id)
                .param("to", to)
                .param("from", from.toArray(String[]::new))
                .update()
            == 1);
  }

  /**
   * Activates the operator with the approved roles when its status generation and active key set
   * are still those the activation request named (re-review N-M1); true if it did.
   */
  public boolean activate(UUID id, List<String> roles, List<UUID> credentialIds, long generation) {
    return db.inTransaction(jdbc -> {
      Optional<Long> current =
          jdbc.sql(
                  "SELECT status_generation FROM platform_operator WHERE id = :id"
                      + " AND status IN ('pending', 'active') FOR UPDATE")
              .param("id", id)
              .query(Long.class)
              .optional();
      if (current.isEmpty() || current.get() != generation) {
        return false;
      }
      List<UUID> keys =
          jdbc.sql(
                  "SELECT id FROM operator_webauthn_credential WHERE operator_id = :id"
                      + " AND status = 'active' ORDER BY id")
              .param("id", id)
              .query(UUID.class)
              .list();
      // Compared as sets: PostgreSQL and Java order UUIDs differently (re-review 2, finding 1).
      if (!new java.util.HashSet<>(keys).equals(new java.util.HashSet<>(credentialIds))) {
        return false;
      }
      return jdbc.sql(
                  "UPDATE platform_operator SET status = 'active', status_changed_at = now(),"
                      + " approved_roles = CAST(:r AS text[]) WHERE id = :id")
              .param("id", id)
              .param("r", roles.toArray(String[]::new))
              .update()
          == 1;
    });
  }

  /** True when the credential (row id) is active. */
  public boolean credentialActive(UUID credentialId) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT 1 FROM operator_webauthn_credential WHERE id = :id AND status = 'active'")
            .param("id", credentialId)
            .query(Integer.class)
            .optional()
            .isPresent());
  }

  /** Active key ids of the operator, sorted. */
  public List<UUID> activeCredentialIds(UUID id) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT id FROM operator_webauthn_credential WHERE operator_id = :id"
                    + " AND status = 'active' ORDER BY id")
            .param("id", id)
            .query(UUID.class)
            .list());
  }

  /** Bootstrap: active with the platform_admin role only. */
  public boolean bootstrapActivate(UUID id) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                    "UPDATE platform_operator SET status = 'active', status_changed_at = now(),"
                        + " approved_roles = ARRAY['platform_admin'] WHERE id = :id"
                        + " AND status = 'pending'")
                .param("id", id)
                .update()
            == 1);
  }

  /** True when some operator is active (the bootstrap is then closed). */
  public boolean anyActive() {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM platform_operator WHERE status = 'active')")
            .query(Boolean.class)
            .single());
  }

  /** Records the one-time bootstrap; false when it already happened. */
  public boolean recordBootstrap(UUID operatorId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                    "INSERT INTO operator_bootstrap (operator_id) VALUES (:o)"
                        + " ON CONFLICT DO NOTHING")
                .param("o", operatorId)
                .update()
            == 1);
  }

  public Optional<Operator> operator(UUID id) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT id, issuer, subject, email, status FROM platform_operator WHERE id = :id")
            .param("id", id)
            .query((rs, n) ->
                new Operator(
                    rs.getObject("id", UUID.class),
                    rs.getString("issuer"),
                    rs.getString("subject"),
                    rs.getString("email"),
                    rs.getString("status")))
            .optional());
  }

  public List<Credential> credentials(UUID operatorId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(CREDENTIAL_COLUMNS + " WHERE operator_id = :o ORDER BY created_at, id")
            .param("o", operatorId)
            .query((rs, n) -> credential(rs))
            .list());
  }

  /** An active-or-not credential of this operator with the raw credential id. */
  public Optional<Credential> credential(UUID operatorId, byte[] rawId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(CREDENTIAL_COLUMNS + " WHERE operator_id = :o AND credential_id = :c")
            .param("o", operatorId)
            .param("c", rawId)
            .query((rs, n) -> credential(rs))
            .optional());
  }

  public boolean credentialExists(byte[] rawId) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT 1 FROM operator_webauthn_credential WHERE credential_id = :c")
            .param("c", rawId)
            .query(Integer.class)
            .optional()
            .isPresent());
  }

  public long countActive(UUID operatorId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT count(*) FROM operator_webauthn_credential WHERE operator_id = :o"
                    + " AND status = 'active'")
            .param("o", operatorId)
            .query(Long.class)
            .single());
  }

  public void insertCredential(
      UUID id,
      UUID operatorId,
      byte[] rawId,
      byte[] attested,
      long signCount,
      boolean uv,
      Boolean backupEligible,
      Boolean backupState,
      UUID aaguid,
      List<String> transports,
      String label) {
    db.inTransaction(jdbc ->
        jdbc.sql(
                "INSERT INTO operator_webauthn_credential (id, operator_id, credential_id,"
                    + " attested_credential_data, sign_count, uv_initialized, backup_eligible,"
                    + " backup_state, aaguid, transports, label) VALUES (:id, :o, :c, :a, :sc, :uv,"
                    + " :be, :bs, :g, CAST(:t AS text[]), :l)")
            .param("id", id)
            .param("o", operatorId)
            .param("c", rawId)
            .param("a", attested)
            .param("sc", signCount)
            .param("uv", uv)
            .param("be", backupEligible)
            .param("bs", backupState)
            .param("g", aaguid)
            .param("t", transports.toArray(String[]::new))
            .param("l", label)
            .update());
  }

  public void recordUse(UUID credentialId, long signCount) {
    db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE operator_webauthn_credential SET sign_count = :sc, last_used_at = now()"
                    + " WHERE id = :id")
            .param("sc", signCount)
            .param("id", credentialId)
            .update());
  }

  public boolean suspend(UUID credentialId, String reason) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE operator_webauthn_credential SET status = 'suspended',"
                    + " status_reason = :r, status_changed_at = now()"
                    + " WHERE id = :id AND status = 'active'")
            .param("r", reason)
            .param("id", credentialId)
            .update())
        == 1;
  }

  /** Revokes every credential of an operator (approved credential reset). */
  public int revokeAll(UUID operatorId, String reason) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE operator_webauthn_credential SET status = 'revoked', status_reason = :r,"
                    + " status_changed_at = now() WHERE operator_id = :o AND status <> 'revoked'")
            .param("r", reason)
            .param("o", operatorId)
            .update());
  }

  /** Deletes the operator's challenges that expired more than an hour ago (review 1.3c L7). */
  public void purgeExpired(UUID operatorId) {
    db.inTransaction(jdbc ->
        jdbc.sql(
                "DELETE FROM operator_step_up_challenge WHERE operator_id = :o"
                    + " AND expires_at < now() - interval '1 hour'")
            .param("o", operatorId)
            .update());
  }

  public long openChallenges(UUID operatorId) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT count(*) FROM operator_step_up_challenge WHERE operator_id = :o"
                    + " AND used_at IS NULL AND expires_at > now()")
            .param("o", operatorId)
            .query(Long.class)
            .single());
  }

  public void insertChallenge(
      UUID id,
      UUID operatorId,
      String sessionHash,
      String purpose,
      String action,
      String resourceType,
      String resourceId,
      String digest,
      byte[] challenge,
      Instant expiresAt) {
    db.inTransaction(jdbc ->
        jdbc.sql(
                "INSERT INTO operator_step_up_challenge (id, operator_id, session_hash, purpose,"
                    + " action, resource_type, resource_id, resource_digest, challenge, expires_at)"
                    + " VALUES (:id, :o, :s, :p, :a, :t, :r, :d, :c, :e)")
            .param("id", id)
            .param("o", operatorId)
            .param("s", sessionHash)
            .param("p", purpose)
            .param("a", action)
            .param("t", resourceType)
            .param("r", resourceId)
            .param("d", digest)
            .param("c", challenge)
            .param("e", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
            .update());
  }

  /** Consumes a matching unexpired step-up challenge of this operator and session (single use). */
  public Optional<Challenge> consume(
      UUID operatorId,
      byte[] challenge,
      String sessionHash,
      String action,
      String resourceType,
      String resourceId,
      String digest) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE operator_step_up_challenge SET used_at = now() WHERE operator_id = :o"
                    + " AND challenge = :c AND session_hash = :s AND purpose = 'step_up'"
                    + " AND action = :a AND resource_type = :t AND resource_id = :r"
                    + " AND resource_digest = :d AND used_at IS NULL AND expires_at > now()"
                    + " RETURNING id, purpose, action, resource_type, resource_id, resource_digest,"
                    + " challenge")
            .param("o", operatorId)
            .param("c", challenge)
            .param("s", sessionHash)
            .param("a", action)
            .param("t", resourceType)
            .param("r", resourceId)
            .param("d", digest)
            .query((rs, n) -> challenge(rs))
            .optional());
  }

  public Optional<Challenge> consumeRegistration(
      UUID operatorId, UUID registrationId, String sessionHash) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE operator_step_up_challenge SET used_at = now() WHERE id = :id"
                    + " AND operator_id = :o AND session_hash = :s AND purpose = 'registration'"
                    + " AND used_at IS NULL AND expires_at > now()"
                    + " RETURNING id, purpose, action, resource_type, resource_id, resource_digest,"
                    + " challenge")
            .param("id", registrationId)
            .param("o", operatorId)
            .param("s", sessionHash)
            .query((rs, n) -> challenge(rs))
            .optional());
  }

  private static Challenge challenge(ResultSet rs) throws SQLException {
    return new Challenge(
        rs.getObject("id", UUID.class),
        rs.getString("purpose"),
        rs.getString("action"),
        rs.getString("resource_type"),
        rs.getString("resource_id"),
        rs.getString("resource_digest"),
        rs.getBytes("challenge"));
  }

  private static Credential credential(ResultSet rs) throws SQLException {
    Array transports = rs.getArray("transports");
    return new Credential(
        rs.getObject("id", UUID.class),
        rs.getBytes("credential_id"),
        rs.getBytes("attested_credential_data"),
        rs.getLong("sign_count"),
        rs.getBoolean("uv_initialized"),
        (Boolean) rs.getObject("backup_eligible"),
        (Boolean) rs.getObject("backup_state"),
        rs.getObject("aaguid", UUID.class),
        transports == null ? List.of() : List.of((String[]) transports.getArray()),
        rs.getString("label"),
        rs.getString("status"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("last_used_at", OffsetDateTime.class));
  }
}
