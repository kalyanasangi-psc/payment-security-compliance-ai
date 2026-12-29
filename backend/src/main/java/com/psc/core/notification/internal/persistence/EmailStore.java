package com.psc.core.notification.internal.persistence;

import com.psc.core.notification.NoticeKind;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Emails to send (V32): queued in the bound tenant, claimed across tenants by a definer. */
@Component
public class EmailStore {

  /** What an email needs, read when it is sent. */
  public record Claimed(UUID id, String kind, String address, String company) {

    @Override
    public String toString() {
      return "Claimed[" + id + "]"; // never the address
    }
  }

  private static final String INSERT =
      "INSERT INTO email_outbox (id, tenant_id, kind, user_id, invitation_id)";

  private final TenantJdbc jdbc;

  EmailStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void queue(UUID userId, NoticeKind kind) {
    jdbc.sql(INSERT + " VALUES (:id, :t, :k, :u, NULL)")
        .param("id", UUID.randomUUID())
        .param("t", tenant())
        .param("k", kind.code())
        .param("u", userId)
        .update();
  }

  /** At most one email of a kind per person and hour: forty new reviews are one email. */
  public void queueUnlessRecent(UUID userId, NoticeKind kind) {
    jdbc.sql(
            INSERT
                + " SELECT :id, :t, :k, :u, NULL WHERE NOT EXISTS (SELECT 1 FROM email_outbox e"
                + " WHERE e.user_id = :u AND e.kind = :k AND e.created_at > now() - interval '1 hour')")
        .param("id", UUID.randomUUID())
        .param("t", tenant())
        .param("k", kind.code())
        .param("u", userId)
        .update();
  }

  /**
   * Nothing for an invitation the tenant does not have, nor for the fourth to one address or the
   * 201st of the tenant within a day: nobody is flooded from here. The invitation itself stays.
   */
  public void queueInvitation(UUID invitationId) {
    jdbc.sql(
            INSERT
                + " SELECT :id, :t, :k, NULL, i.id FROM invitation i WHERE i.id = :i"
                + " AND (SELECT count(*) FROM email_outbox e JOIN invitation o ON o.id = e.invitation_id"
                + "   WHERE o.email = i.email AND e.created_at > now() - interval '1 day') < 3"
                + " AND (SELECT count(*) FROM email_outbox e WHERE e.invitation_id IS NOT NULL"
                + "   AND e.created_at > now() - interval '1 day') < 200")
        .param("id", UUID.randomUUID())
        .param("t", tenant())
        .param("k", NoticeKind.INVITATION.code())
        .param("i", invitationId)
        .update();
  }

  @Transactional
  public List<Claimed> claim(int batch) {
    return jdbc.sql(
            "SELECT email_id, email_kind, address, company FROM claim_notification_emails(:b)")
        .param("b", batch)
        .query((rs, n) ->
            new Claimed(
                rs.getObject("email_id", UUID.class),
                rs.getString("email_kind"),
                rs.getString("address"),
                rs.getString("company")))
        .list();
  }

  @Transactional
  public void settle(UUID id) {
    jdbc.sql("SELECT settle_notification_email(:id)").param("id", id).query(Boolean.class).single();
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }
}
