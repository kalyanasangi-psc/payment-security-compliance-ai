package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.Array;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Identity providers, users, invitations and memberships. */
@Component
public class IdentityRepository {

  /** A federated identity provider mapped to its tenant (ADR-0009). */
  public record IdpRef(UUID id, UUID tenantId) {}

  /**
   * An active membership in the bound tenant.
   *
   * @param tenantWide true for scope {@code {"type":"tenant"}}
   * @param productIds products of a {@code {"type":"products"}} scope
   */
  public record MembershipRef(
      UUID id, UUID tenantId, List<String> roles, boolean tenantWide, Set<UUID> productIds) {}

  /** A pending invitation. */
  public record Invitation(UUID id, String kind, List<String> roles) {}

  /** One of the signed-in user's memberships, across tenants. */
  public record MyMembership(
      UUID membershipId,
      UUID tenantId,
      String tenantName,
      String kind,
      List<String> roles,
      boolean home,
      OffsetDateTime validTo) {}

  /** A membership of the active tenant. */
  public record TenantMember(
      UUID membershipId,
      UUID userId,
      String email,
      String kind,
      List<String> roles,
      OffsetDateTime validTo) {}

  private static final String ACTIVE =
      " AND m.valid_from <= now() AND (m.valid_to IS NULL OR m.valid_to > now())";

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  IdentityRepository(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  public Optional<IdpRef> findIdentityProvider(String issuer, String idpKey) {
    return jdbc.sql(
            "SELECT i.id, i.tenant_id FROM identity_provider i JOIN tenant t ON t.id = i.tenant_id"
                + " WHERE i.issuer = :i AND i.idp_key = :k AND t.status = 'active'")
        .param("i", issuer)
        .param("k", idpKey)
        .query((rs, n) ->
            new IdpRef(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class)))
        .optional();
  }

  public Optional<UUID> findUser(UUID identityProviderId, String subject) {
    return jdbc.sql("SELECT id FROM app_user WHERE identity_provider_id = :i AND subject = :s")
        .param("i", identityProviderId)
        .param("s", subject)
        .query(UUID.class)
        .optional();
  }

  /** The user's active home membership in the bound tenant. */
  public Optional<MembershipRef> activeMembershipOfUser(UUID userId) {
    return jdbc.sql(
            "SELECT m.id, m.tenant_id, m.roles, m.scope::text AS scope FROM membership m"
                + " JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'"
                + " WHERE m.user_id = :u"
                + ACTIVE)
        .param("u", userId)
        .query((rs, n) -> membership(rs))
        .optional();
  }

  /** The membership if it is still active and belongs to the user (checked on every request). */
  public Optional<MembershipRef> activeMembership(UUID membershipId, UUID userId) {
    return jdbc.sql(
            "SELECT m.id, m.tenant_id, m.roles, m.scope::text AS scope FROM membership m"
                + " JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'"
                + " WHERE m.id = :m AND m.user_id = :u"
                + ACTIVE)
        .param("m", membershipId)
        .param("u", userId)
        .query((rs, n) -> membership(rs))
        .optional();
  }

  /** Locks a pending, unexpired invitation for this IdP and verified email in the bound tenant. */
  public Optional<Invitation> lockInvitation(UUID identityProviderId, String email) {
    return jdbc.sql(
            "SELECT id, kind, roles FROM invitation WHERE identity_provider_id = :i AND email = :e"
                + " AND accepted_at IS NULL AND expires_at > now()"
                + " ORDER BY created_at LIMIT 1 FOR UPDATE")
        .param("i", identityProviderId)
        .param("e", email)
        .query((rs, n) ->
            new Invitation(
                rs.getObject("id", UUID.class),
                rs.getString("kind"),
                strings(rs.getArray("roles"))))
        .optional();
  }

  public UUID insertUser(UUID identityProviderId, String subject, String email) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO app_user (id, identity_provider_id, subject, email)"
                + " VALUES (:id, :i, :s, :e)")
        .param("id", id)
        .param("i", identityProviderId)
        .param("s", subject)
        .param("e", email)
        .update();
    return id;
  }

  public UUID insertHomeMembership(UUID userId, String kind, List<String> roles) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO membership (id, tenant_id, user_id, kind, roles, is_home)"
                + " VALUES (:id, :t, :u, :k, CAST(:r AS text[]), true)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("u", userId)
        .param("k", kind)
        .param("r", roles.toArray(String[]::new))
        .update();
    return id;
  }

  public void markInvitationAccepted(UUID invitationId) {
    jdbc.sql("UPDATE invitation SET accepted_at = now() WHERE id = :id")
        .param("id", invitationId)
        .update();
  }

  /**
   * Memberships of the signed-in user (database setting {@code app.user_id}) in all tenants,
   * through the SECURITY DEFINER function. There is no user parameter by design.
   */
  public List<MyMembership> userMemberships() {
    return jdbc.sql(
            "SELECT membership_id, tenant_id, tenant_name, kind, roles, is_home, valid_to"
                + " FROM user_memberships()")
        .query((rs, n) ->
            new MyMembership(
                rs.getObject("membership_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("tenant_name"),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                rs.getBoolean("is_home"),
                rs.getObject("valid_to", OffsetDateTime.class)))
        .list();
  }

  public List<TenantMember> tenantMembers(UUID after, int limit) {
    return jdbc.sql(
            "SELECT m.id, m.user_id, u.email, m.kind, m.roles, m.valid_to FROM membership m"
                + " JOIN app_user u ON u.id = m.user_id"
                + " WHERE (CAST(:a AS uuid) IS NULL OR m.id > :a) ORDER BY m.id LIMIT :l")
        .param("a", after)
        .param("l", limit + 1)
        .query((rs, n) ->
            new TenantMember(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getString("email"),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                rs.getObject("valid_to", OffsetDateTime.class)))
        .list();
  }

  private MembershipRef membership(java.sql.ResultSet rs) throws SQLException {
    JsonNode scope = json.readTree(rs.getString("scope"));
    boolean tenantWide = "tenant".equals(scope.path("type").asString(""));
    return new MembershipRef(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        strings(rs.getArray("roles")),
        tenantWide,
        tenantWide ? Set.of() : productIds(scope));
  }

  /** Products of a products scope; anything unexpected yields no products (fail closed). */
  private static Set<UUID> productIds(JsonNode scope) {
    if (!"products".equals(scope.path("type").asString(""))) {
      return Set.of();
    }
    List<UUID> ids = new ArrayList<>();
    for (JsonNode id : scope.path("productIds")) {
      try {
        ids.add(UUID.fromString(id.asString("")));
      } catch (IllegalArgumentException e) {
        return Set.of();
      }
    }
    return Set.copyOf(ids);
  }

  private static List<String> strings(Array array) throws SQLException {
    Object[] values = (Object[]) array.getArray();
    List<String> result = new ArrayList<>(values.length);
    for (Object value : values) {
      result.add((String) value);
    }
    return List.copyOf(result);
  }
}
