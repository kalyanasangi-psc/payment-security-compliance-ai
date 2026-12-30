package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/** Who is named to sign permissions for security tests (V37), in the bound tenant. */
@Component
public class SignatoryStore {

  /** A naming that has not ended; {@code confirmed} once a second administrator agreed. */
  public record Naming(
      UUID id, UUID membershipId, UUID userId, UUID proposedBy, boolean confirmed) {}

  /** Access that ended and was given again starts without the earlier naming. */
  private static final String LIVE =
      "SELECT s.id, s.membership_id, s.user_id, s.proposed_by, s.confirmed_at IS NOT NULL AS confirmed"
          + " FROM testing_signatory s JOIN membership m ON m.tenant_id = s.tenant_id"
          + " AND m.id = s.membership_id WHERE s.ended_at IS NULL AND m.valid_from <= s.proposed_at"
          + " AND (m.valid_to IS NULL OR m.valid_to > now())";

  private final TenantJdbc jdbc;

  SignatoryStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public List<Naming> live() {
    return jdbc.sql(LIVE).query(SignatoryStore::naming).list();
  }

  public Optional<Naming> live(UUID membershipId) {
    return jdbc.sql(LIVE + " AND s.membership_id = :m")
        .param("m", membershipId)
        .query(SignatoryStore::naming)
        .optional();
  }

  public UUID propose(UUID membershipId, UUID userId, UUID by) {
    end(membershipId, by); // a naming from before the person's access ended
    UUID id = UUID.randomUUID();
    try {
      jdbc.sql(
              "INSERT INTO testing_signatory (id, tenant_id, membership_id, user_id, proposed_by)"
                  + " VALUES (:id, :t, :m, :u, :by)")
          .param("id", id)
          .param("t", TenantContextHolder.require().tenantId())
          .param("m", membershipId)
          .param("u", userId)
          .param("by", by)
          .update();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict("SIGNATORY_CHANGED", "Somebody else changed this; load it again");
    }
    return id;
  }

  public boolean confirm(UUID id, UUID by) {
    return jdbc.sql(
                "UPDATE testing_signatory SET confirmed_by = :by, confirmed_at = now()"
                    + " WHERE id = :id AND confirmed_at IS NULL AND ended_at IS NULL")
            .param("id", id)
            .param("by", by)
            .update()
        == 1;
  }

  public boolean end(UUID membershipId, UUID by) {
    return jdbc.sql(
                "UPDATE testing_signatory SET ended_by = :by, ended_at = now()"
                    + " WHERE membership_id = :m AND ended_at IS NULL")
            .param("m", membershipId)
            .param("by", by)
            .update()
        > 0;
  }

  private static Naming naming(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    return new Naming(
        rs.getObject("id", UUID.class),
        rs.getObject("membership_id", UUID.class),
        rs.getObject("user_id", UUID.class),
        rs.getObject("proposed_by", UUID.class),
        rs.getBoolean("confirmed"));
  }
}
