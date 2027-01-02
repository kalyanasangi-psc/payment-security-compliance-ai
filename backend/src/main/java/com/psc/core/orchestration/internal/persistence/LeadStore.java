package com.psc.core.orchestration.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Which versions Core leads and what each waits for (V50). */
@Component
public class LeadStore {

  /** A version to look at, and the lease that lets Core work on it. */
  public record Claim(UUID versionId, UUID lease) {}

  /** The row of a version. */
  public record Lead(
      boolean led, UUID userId, OffsetDateTime since, String waiting, String waitingStep) {}

  private final TenantJdbc jdbc;

  LeadStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The next due one of all companies, for five minutes. In its own transaction. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<Claim> claim() {
    return jdbc.sql("SELECT version, version_lease FROM claim_led_assessment()")
        .query((rs, n) ->
            new Claim(
                rs.getObject("version", UUID.class), rs.getObject("version_lease", UUID.class)))
        .optional();
  }

  /** Gives the lease back; nothing if it is no longer held or the lead was switched off. */
  public void settle(Claim claim, String waiting, String step, Duration again) {
    jdbc.sql(
            "UPDATE assessment_lead SET waiting = :w, waiting_step = :s, lease = NULL,"
                + " lease_until = NULL, due_at = now() + make_interval(secs => :again)"
                + " WHERE version_id = :v AND lease = :l AND led")
        .param("w", waiting)
        .param("s", step, Types.VARCHAR)
        .param("again", (double) again.toSeconds())
        .param("v", claim.versionId())
        .param("l", claim.lease())
        .update();
  }

  public Optional<Lead> find(UUID versionId) {
    return jdbc.sql(
            "SELECT led, user_id, since, waiting, waiting_step FROM assessment_lead"
                + " WHERE version_id = :v")
        .param("v", versionId)
        .query((rs, n) ->
            new Lead(
                rs.getBoolean("led"),
                rs.getObject("user_id", UUID.class),
                rs.getObject("since", OffsetDateTime.class),
                rs.getString("waiting"),
                rs.getString("waiting_step")))
        .optional();
  }

  /** In the name of the caller, due at once. */
  public void switchOn(UUID versionId) {
    TenantContext me = TenantContextHolder.require();
    try {
      jdbc.sql(
              "INSERT INTO assessment_lead (tenant_id, version_id, led, user_id, membership_id)"
                  + " VALUES (:t, :v, true, :u, :m) ON CONFLICT (tenant_id, version_id) DO UPDATE"
                  + " SET led = true, user_id = excluded.user_id,"
                  + " membership_id = excluded.membership_id, waiting = NULL, waiting_step = NULL,"
                  + " due_at = now(), lease = NULL, lease_until = NULL")
          .param("t", me.tenantId())
          .param("v", versionId)
          .param("u", me.userId().orElseThrow())
          .param("m", me.membershipId().orElseThrow())
          .update();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter("version_immutable"::equals).isPresent()) {
        throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      }
      throw e;
    }
  }

  /** Whoever works on it right now finishes the step, and no other follows. */
  public void switchOff(UUID versionId, String why) {
    jdbc.sql(
            "UPDATE assessment_lead SET led = false, waiting = :w, waiting_step = NULL,"
                + " lease = NULL, lease_until = NULL WHERE version_id = :v AND led")
        .param("w", why, Types.VARCHAR)
        .param("v", versionId)
        .update();
  }
}
