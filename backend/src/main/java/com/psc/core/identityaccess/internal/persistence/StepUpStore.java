package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Challenges and credentials. RLS limits both to the signed-in user (and tenant for challenges).
 */
@Component
public class StepUpStore {

  /** A challenge as stored. */
  public record Challenge(
      UUID id,
      String purpose,
      String action,
      String resourceType,
      String resourceId,
      String resourceDigest,
      byte[] challenge) {}

  /** A stored credential (public data only). */
  public record Credential(
      UUID id,
      byte[] credentialId,
      byte[] attestedCredentialData,
      long signCount,
      boolean uvInitialized,
      Boolean backupEligible,
      Boolean backupState,
      UUID aaguid,
      List<String> transports,
      String label,
      String status,
      OffsetDateTime createdAt,
      OffsetDateTime lastUsedAt) {}

  private static final String CREDENTIAL_COLUMNS =
      "id, credential_id, attested_credential_data, sign_count, uv_initialized, backup_eligible,"
          + " backup_state, aaguid, transports, label, status, created_at, last_used_at";

  private final TenantJdbc jdbc;

  StepUpStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insertChallenge(
      UUID id,
      String sessionHash,
      String purpose,
      String action,
      String resourceType,
      String resourceId,
      String resourceDigest,
      byte[] challenge,
      Instant expiresAt) {
    TenantContext context = TenantContextHolder.require();
    jdbc.sql(
            "INSERT INTO step_up_challenge (id, tenant_id, user_id, membership_id, session_hash,"
                + " purpose, action, resource_type, resource_id, resource_digest, challenge,"
                + " expires_at) VALUES (:id, :t, :u, :m, :s, :p, :a, :rt, :ri, :rd, :c, :e)")
        .param("id", id)
        .param("t", context.tenantId())
        .param("u", context.userId().orElseThrow())
        .param("m", context.membershipId().orElseThrow())
        .param("s", sessionHash)
        .param("p", purpose)
        .param("a", action)
        .param("rt", resourceType)
        .param("ri", resourceId)
        .param("rd", resourceDigest)
        .param("c", challenge)
        .param("e", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
        .update();
  }

  /**
   * Consumes an unused, unexpired challenge of this session and membership that matches the binding
   * exactly. Returns empty when nothing matches (replay, expiry, other session or binding).
   */
  public Optional<Challenge> consume(
      byte[] challenge,
      String sessionHash,
      String purpose,
      String action,
      String resourceType,
      String resourceId,
      String resourceDigest) {
    TenantContext context = TenantContextHolder.require();
    return jdbc.sql(
            "UPDATE step_up_challenge SET used_at = now()"
                + " WHERE challenge = :c AND session_hash = :s AND membership_id = :m"
                + " AND purpose = :p AND action = :a AND resource_type = :rt AND resource_id = :ri"
                + " AND resource_digest = :rd AND used_at IS NULL AND expires_at > now()"
                + " RETURNING id, purpose, action, resource_type, resource_id, resource_digest,"
                + " challenge")
        .param("c", challenge)
        .param("s", sessionHash)
        .param("m", context.membershipId().orElseThrow())
        .param("p", purpose)
        .param("a", action)
        .param("rt", resourceType)
        .param("ri", resourceId)
        .param("rd", resourceDigest)
        .query((rs, n) ->
            new Challenge(
                rs.getObject("id", UUID.class),
                rs.getString("purpose"),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_id"),
                rs.getString("resource_digest"),
                rs.getBytes("challenge")))
        .optional();
  }

  /** Registration challenge by id (for completing a registration). */
  public Optional<Challenge> consumeRegistration(UUID registrationId, String sessionHash) {
    TenantContext context = TenantContextHolder.require();
    return jdbc.sql(
            "UPDATE step_up_challenge SET used_at = now() WHERE id = :id AND purpose = 'registration'"
                + " AND session_hash = :s AND membership_id = :m AND used_at IS NULL"
                + " AND expires_at > now() RETURNING id, purpose, action, resource_type,"
                + " resource_id, resource_digest, challenge")
        .param("id", registrationId)
        .param("s", sessionHash)
        .param("m", context.membershipId().orElseThrow())
        .query((rs, n) ->
            new Challenge(
                rs.getObject("id", UUID.class),
                rs.getString("purpose"),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_id"),
                rs.getString("resource_digest"),
                rs.getBytes("challenge")))
        .optional();
  }

  /** Unused, unexpired challenges of the user in the active tenant (RLS). */
  public long openChallenges() {
    return jdbc.sql(
            "SELECT count(*) FROM step_up_challenge WHERE used_at IS NULL AND expires_at > now()")
        .query(Long.class)
        .single();
  }

  /** Serialises credential changes of the signed-in user (enrolment and removal races, L1/L2). */
  public void lockUser() {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))")
        .param("k", "credentials:" + TenantContextHolder.require().userId().orElseThrow())
        .query(rs -> {});
  }

  public List<Credential> credentials() {
    return jdbc.sql(
            "SELECT " + CREDENTIAL_COLUMNS + " FROM webauthn_credential ORDER BY created_at")
        .query((rs, n) -> credential(rs))
        .list();
  }

  public Optional<Credential> credentialByRawId(byte[] credentialId) {
    return jdbc.sql(
            "SELECT " + CREDENTIAL_COLUMNS + " FROM webauthn_credential WHERE credential_id = :c")
        .param("c", credentialId)
        .query((rs, n) -> credential(rs))
        .optional();
  }

  public long countAll() {
    return jdbc.sql("SELECT count(*) FROM webauthn_credential").query(Long.class).single();
  }

  public long countActive() {
    return jdbc.sql("SELECT count(*) FROM webauthn_credential WHERE status = 'active'")
        .query(Long.class)
        .single();
  }

  public void insertCredential(
      UUID id,
      byte[] credentialId,
      byte[] attestedCredentialData,
      long signCount,
      boolean uvInitialized,
      Boolean backupEligible,
      Boolean backupState,
      UUID aaguid,
      List<String> transports,
      String label) {
    jdbc.sql(
            "INSERT INTO webauthn_credential (id, user_id, credential_id, attested_credential_data,"
                + " sign_count, uv_initialized, backup_eligible, backup_state, aaguid, transports,"
                + " label) VALUES (:id, :u, :c, :a, :sc, :uv, :be, :bs, :g, CAST(:tr AS text[]), :l)")
        .param("id", id)
        .param("u", TenantContextHolder.require().userId().orElseThrow())
        .param("c", credentialId)
        .param("a", attestedCredentialData)
        .param("sc", signCount)
        .param("uv", uvInitialized)
        .param("be", backupEligible)
        .param("bs", backupState)
        .param("g", aaguid)
        .param("tr", transports.toArray(String[]::new))
        .param("l", label)
        .update();
  }

  public void recordUse(UUID id, long signCount) {
    jdbc.sql(
            "UPDATE webauthn_credential SET sign_count = GREATEST(sign_count, :s),"
                + " last_used_at = now() WHERE id = :id")
        .param("s", signCount)
        .param("id", id)
        .update();
  }

  /** Moves the user's own credential to a new status; returns whether a row changed. */
  public boolean setStatus(UUID id, String fromStatus, String toStatus, String reason) {
    return jdbc.sql(
                "UPDATE webauthn_credential SET status = :to, status_reason = :r,"
                    + " status_changed_at = now() WHERE id = :id AND status = :from")
            .param("to", toStatus)
            .param("r", reason)
            .param("id", id)
            .param("from", fromStatus)
            .update()
        > 0;
  }

  /** Revokes all suspended credentials of the user (recovery completion). */
  public int revokeSuspended() {
    return jdbc.sql(
            "UPDATE webauthn_credential SET status = 'revoked', status_reason = 'recovery_completed',"
                + " status_changed_at = now() WHERE status = 'suspended'")
        .update();
  }

  private static Credential credential(java.sql.ResultSet rs) throws java.sql.SQLException {
    Object[] transports = (Object[]) rs.getArray("transports").getArray();
    List<String> list = new java.util.ArrayList<>();
    for (Object t : transports) {
      list.add((String) t);
    }
    return new Credential(
        rs.getObject("id", UUID.class),
        rs.getBytes("credential_id"),
        rs.getBytes("attested_credential_data"),
        rs.getLong("sign_count"),
        rs.getBoolean("uv_initialized"),
        (Boolean) rs.getObject("backup_eligible"),
        (Boolean) rs.getObject("backup_state"),
        rs.getObject("aaguid", UUID.class),
        List.copyOf(list),
        rs.getString("label"),
        rs.getString("status"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("last_used_at", OffsetDateTime.class));
  }
}
