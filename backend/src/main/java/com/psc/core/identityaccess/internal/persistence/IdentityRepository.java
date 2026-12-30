package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.Array;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
   * @param assessmentIds assessments of a {@code {"type":"assessments"}} scope
   */
  public record MembershipRef(
      UUID id,
      UUID tenantId,
      List<String> roles,
      boolean tenantWide,
      Set<UUID> productIds,
      Set<UUID> assessmentIds) {}

  /** A pending member invitation. */
  public record Invitation(
      UUID id, String kind, List<String> roles, String scopeJson, OffsetDateTime validTo) {}

  /** A pending guest invitation addressed to the signed-in user. */
  public record GuestInvitation(
      UUID invitationId,
      String tenantName,
      String kind,
      List<String> roles,
      OffsetDateTime validTo,
      OffsetDateTime expiresAt,
      Integer productCount,
      Integer assessmentCount) {}

  /** A membership of the active tenant, for revocation checks. */
  public record TenantMembership(
      UUID id, UUID userId, List<String> roles, OffsetDateTime validTo, boolean active) {}

  /** One of the signed-in user's memberships, across tenants. */
  public record MyMembership(
      UUID membershipId,
      UUID tenantId,
      String tenantName,
      String kind,
      List<String> roles,
      boolean home,
      OffsetDateTime validTo) {}

  /** A membership of the active tenant; {@code productIds} null = all products. */
  public record TenantMember(
      UUID membershipId,
      UUID userId,
      String email,
      String kind,
      List<String> roles,
      OffsetDateTime validTo,
      List<UUID> productIds,
      List<UUID> assessmentIds,
      boolean ended) {}

  /**
   * Active now. A grant with immediate effect (valid_from equal to created_at, both from the same
   * now()) is active from creation, so a database clock stepping back up to 5 seconds cannot end a
   * new session (V10, created_at set by the database and immutable); a future-dated grant still
   * waits for valid_from.
   */
  private static final String ACTIVE =
      " AND (m.valid_from <= now()"
          + " OR (m.valid_from <= m.created_at AND m.created_at <= now() + interval '5 seconds'))"
          + " AND (m.valid_to IS NULL OR m.valid_to > now())";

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

  public record ActiveContact(UUID userId, String email, MembershipRef membership) {}

  /**
   * Active memberships with one of the roles and the product in scope, or the single assessment
   * when one is given, with email addresses.
   */
  public List<ActiveContact> activeContacts(UUID productId, UUID assessmentId, String... roles) {
    return jdbc.sql(
            "SELECT m.id, m.tenant_id, m.roles, m.scope::text AS scope, m.user_id, u.email"
                + " FROM membership m"
                + " JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'"
                + " JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.roles && CAST(:r AS text[]) AND (m.scope ->> 'type' = 'tenant'"
                + " OR m.scope -> 'productIds' @> to_jsonb(CAST(:p AS text))"
                + " OR m.scope -> 'assessmentIds' @> to_jsonb(CAST(:a AS text)))"
                + ACTIVE
                + " ORDER BY u.email, m.user_id")
        .param("r", roles)
        .param("p", productId.toString())
        .param("a", assessmentId == null ? null : assessmentId.toString())
        .query((rs, n) ->
            new ActiveContact(
                rs.getObject("user_id", UUID.class), rs.getString("email"), membership(rs)))
        .list();
  }

  /** Active tenant-wide administrators, with email addresses. */
  public List<ActiveContact> administrators() {
    return jdbc.sql(
            "SELECT m.id, m.tenant_id, m.roles, m.scope::text AS scope, m.user_id, u.email"
                + " FROM membership m"
                + " JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'"
                + " JOIN app_user u ON u.id = m.user_id"
                + " WHERE 'org_admin' = ANY(m.roles) AND m.scope ->> 'type' = 'tenant'"
                + ACTIVE
                + " ORDER BY m.user_id")
        .query((rs, n) ->
            new ActiveContact(
                rs.getObject("user_id", UUID.class), rs.getString("email"), membership(rs)))
        .list();
  }

  /** An invitation nobody has accepted yet; it may have expired. */
  public record OpenInvitation(
      UUID invitationId,
      String email,
      String kind,
      List<String> roles,
      List<UUID> productIds,
      List<UUID> assessmentIds,
      OffsetDateTime validTo,
      OffsetDateTime expiresAt,
      boolean expired,
      String createdBy,
      OffsetDateTime createdAt) {}

  /** The active tenant's invitations that were neither accepted nor withdrawn, newest first. */
  public List<OpenInvitation> openInvitations(OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            "SELECT i.id, i.email, i.kind, i.roles, i.scope::text AS scope, i.valid_to,"
                + " i.expires_at, i.expires_at <= now() AS expired, u.email AS invited_by,"
                + " i.created_at FROM invitation i LEFT JOIN app_user u ON u.id = i.created_by"
                + " WHERE i.accepted_at IS NULL AND i.cancelled_at IS NULL"
                + " AND (CAST(:c AS timestamptz) IS NULL"
                + " OR (i.created_at, i.id) < (CAST(:c AS timestamptz), CAST(:i AS uuid)))"
                + " ORDER BY i.created_at DESC, i.id DESC LIMIT :l")
        .param("c", beforeTime)
        .param("i", beforeId)
        .param("l", limit)
        .query((rs, n) ->
            new OpenInvitation(
                rs.getObject("id", UUID.class),
                rs.getString("email"),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                limitedTo(rs.getString("scope")),
                assessments(rs.getString("scope")),
                rs.getObject("valid_to", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getBoolean("expired"),
                rs.getString("invited_by"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  public Map<UUID, String> emails(Set<UUID> userIds) {
    Map<UUID, String> emails = new HashMap<>();
    jdbc.sql(
            "SELECT id, email FROM app_user WHERE id = ANY(CAST(:u AS uuid[])) AND email IS NOT NULL")
        .param("u", userIds.toArray(UUID[]::new))
        .query((rs, n) -> emails.put(rs.getObject("id", UUID.class), rs.getString("email")))
        .list();
    return emails;
  }

  /** The users themselves and every other user the tenant knows with the same address. */
  public Set<UUID> samePeople(Set<UUID> userIds) {
    Set<UUID> people = new HashSet<>(userIds);
    people.addAll(
        jdbc.sql(
                "SELECT DISTINCT b.id FROM app_user a JOIN app_user b ON lower(b.email) = lower(a.email)"
                    + " WHERE a.id = ANY(CAST(:u AS uuid[]))")
            .param("u", userIds.toArray(UUID[]::new))
            .query(UUID.class)
            .list());
    return people;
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
            "SELECT id, kind, roles, scope::text AS scope, valid_to FROM invitation"
                + " WHERE identity_provider_id = :i AND email = :e AND NOT guest AND cancelled_at IS NULL"
                + " AND accepted_at IS NULL AND expires_at > now()"
                + " ORDER BY created_at LIMIT 1 FOR UPDATE")
        .param("i", identityProviderId)
        .param("e", email)
        .query((rs, n) ->
            new Invitation(
                rs.getObject("id", UUID.class),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                rs.getString("scope"),
                rs.getObject("valid_to", OffsetDateTime.class)))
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

  public UUID insertHomeMembership(UUID userId, Invitation invitation) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO membership (id, tenant_id, user_id, kind, roles, scope, is_home, valid_to)"
                + " VALUES (:id, :t, :u, :k, CAST(:r AS text[]), CAST(:s AS jsonb), true, :v)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("u", userId)
        .param("k", invitation.kind())
        .param("r", invitation.roles().toArray(String[]::new))
        .param("s", invitation.scopeJson())
        .param("v", invitation.validTo())
        .update();
    return id;
  }

  /** Gives an ended home membership of the bound tenant the invitation's roles, scope and end. */
  public boolean renewHomeMembership(UUID userId, Invitation invitation) {
    return jdbc.sql(
                "UPDATE membership SET kind = :k, roles = CAST(:r AS text[]),"
                    + " scope = CAST(:s AS jsonb), valid_from = now(), valid_to = :v"
                    + " WHERE tenant_id = :t AND user_id = :u AND is_home AND valid_to <= now()")
            .param("k", invitation.kind())
            .param("r", invitation.roles().toArray(String[]::new))
            .param("s", invitation.scopeJson())
            .param("v", invitation.validTo())
            .param("t", TenantContextHolder.require().tenantId())
            .param("u", userId)
            .update()
        == 1;
  }

  /**
   * Records the email the IdP presented at sign-in; verified time only when the IdP verified it.
   */
  public void updateEmail(UUID userId, String email, boolean verified) {
    jdbc.sql(
            "UPDATE app_user SET email = :e,"
                + " email_verified_at = CASE WHEN :v THEN now() ELSE NULL END WHERE id = :id")
        .param("e", email)
        .param("v", verified)
        .param("id", userId)
        .update();
  }

  /** Email of the signed-in user (visible as self through app.user_id). */
  public Optional<String> currentUserEmail(UUID userId) {
    List<String> emails =
        jdbc.sql("SELECT email FROM app_user WHERE id = :id AND email IS NOT NULL")
            .param("id", userId)
            .query(String.class)
            .list();
    return emails.stream().findFirst();
  }

  /** IdPs mapped to the active tenant. */
  public List<UUID> tenantIdentityProviders() {
    return jdbc.sql("SELECT id FROM identity_provider WHERE tenant_id = :t ORDER BY id")
        .param("t", TenantContextHolder.require().tenantId())
        .query(UUID.class)
        .list();
  }

  /** Inserts an invitation in the active tenant. */
  public UUID insertInvitation(NewInvitation invitation) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO invitation (id, tenant_id, identity_provider_id, guest, approved_by, email,"
                + " kind, roles, scope, valid_to, expires_at, created_by)"
                + " VALUES (:id, :t, :i, :g, :a, :e, :k, CAST(:r AS text[]), CAST(:s AS jsonb), :v,"
                + " :x, :c)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("i", invitation.identityProviderId())
        .param("g", invitation.guest())
        .param("a", invitation.approvedBy())
        .param("e", invitation.email())
        .param("k", invitation.kind())
        .param("r", invitation.roles().toArray(String[]::new))
        .param("s", invitation.scopeJson())
        .param("v", invitation.validTo())
        .param("x", invitation.expiresAt())
        .param("c", invitation.createdBy())
        .update();
    return id;
  }

  /** Values of a new invitation. */
  public record NewInvitation(
      UUID identityProviderId,
      boolean guest,
      UUID approvedBy,
      String email,
      String kind,
      List<String> roles,
      String scopeJson,
      OffsetDateTime validTo,
      OffsetDateTime expiresAt,
      UUID createdBy) {}

  public Optional<TenantMembership> tenantMembership(UUID membershipId) {
    return jdbc.sql(
            "SELECT m.id, m.user_id, m.roles, m.valid_to,"
                + " ((m.valid_from <= now()"
                + " OR (m.valid_from <= m.created_at AND m.created_at <= now() + interval '5 seconds'))"
                + " AND (m.valid_to IS NULL OR m.valid_to > now())) AS active"
                + " FROM membership m WHERE m.id = :id")
        .param("id", membershipId)
        .query((rs, n) ->
            new TenantMembership(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                strings(rs.getArray("roles")),
                rs.getObject("valid_to", OffsetDateTime.class),
                rs.getBoolean("active")))
        .optional();
  }

  /** Active memberships holding {@code role} in the active tenant, excluding one membership. */
  public long activeWithRoleExcluding(String role, UUID excluded) {
    return jdbc.sql(
            "SELECT count(*) FROM membership m WHERE :r = ANY(m.roles) AND m.id <> :x"
                + " AND m.scope = '{\"type\":\"tenant\"}'::jsonb"
                + ACTIVE)
        .param("r", role)
        .param("x", excluded)
        .query(Long.class)
        .single();
  }

  /** Serialises administrator changes in the active tenant (last-admin check, L2). */
  public void lockTenantAdministration() {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))")
        .param("k", "tenant-admins:" + TenantContextHolder.require().tenantId())
        .query(rs -> {});
  }

  /** Cancels a pending invitation of the active tenant; returns whether one was cancelled. */
  public boolean cancelInvitation(UUID invitationId, UUID cancelledBy) {
    return jdbc.sql(
                "UPDATE invitation SET cancelled_at = now(), cancelled_by = :b WHERE id = :id"
                    + " AND accepted_at IS NULL AND cancelled_at IS NULL")
            .param("b", cancelledBy)
            .param("id", invitationId)
            .update()
        > 0;
  }

  /**
   * Withdraws every open invitation of a person's address: an earlier one must not bring back
   * somebody whose access was withdrawn.
   */
  public void cancelInvitationsOf(UUID userId, UUID cancelledBy) {
    jdbc.sql(
            "UPDATE invitation SET cancelled_at = now(), cancelled_by = :b"
                + " WHERE email = (SELECT u.email FROM app_user u WHERE u.id = :u)"
                + " AND accepted_at IS NULL AND cancelled_at IS NULL")
        .param("b", cancelledBy)
        .param("u", userId)
        .update();
  }

  /** Whether an invitation of this address can still be accepted. */
  public boolean hasOpenInvitation(String email) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM invitation WHERE email = :e AND accepted_at IS NULL"
                + " AND cancelled_at IS NULL AND expires_at > now())")
        .param("e", email)
        .query(Boolean.class)
        .single();
  }

  public boolean endMembership(UUID membershipId) {
    return jdbc.sql(
                "UPDATE membership SET valid_to = now() WHERE id = :id"
                    + " AND (valid_to IS NULL OR valid_to > now())")
            .param("id", membershipId)
            .update()
        > 0;
  }

  public List<GuestInvitation> myGuestInvitations() {
    return jdbc.sql(
            "SELECT invitation_id, tenant_name, kind, roles, valid_to, expires_at, product_count,"
                + " assessment_count FROM my_guest_invitations()")
        .query((rs, n) ->
            new GuestInvitation(
                rs.getObject("invitation_id", UUID.class),
                rs.getString("tenant_name"),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                rs.getObject("valid_to", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getObject("product_count", Integer.class),
                rs.getObject("assessment_count", Integer.class)))
        .list();
  }

  /** Accepts a guest invitation through the definer function; empty when not acceptable. */
  public Optional<MyMembership> acceptGuestInvitation(UUID invitationId, String correlationId) {
    return jdbc.sql(
            "SELECT membership_id, tenant_id, tenant_name, kind, roles, valid_to"
                + " FROM accept_guest_invitation(:i, :c)")
        .param("i", invitationId)
        .param("c", correlationId)
        .query((rs, n) ->
            new MyMembership(
                rs.getObject("membership_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("tenant_name"),
                rs.getString("kind"),
                strings(rs.getArray("roles")),
                false,
                rs.getObject("valid_to", OffsetDateTime.class)))
        .optional();
  }

  /** Active credential count per member of the active tenant. */
  public java.util.Map<UUID, Integer> memberCredentialStatus() {
    java.util.Map<UUID, Integer> result = new java.util.HashMap<>();
    jdbc.sql("SELECT user_id, active_credentials FROM tenant_member_credential_status()")
        .query(rs -> {
          result.put(rs.getObject("user_id", UUID.class), rs.getInt("active_credentials"));
        });
    return java.util.Map.copyOf(result);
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
            "SELECT m.id, m.user_id, u.email, m.kind, m.roles, m.valid_to, m.scope::text AS scope,"
                + " coalesce(m.valid_to <= now(), false) AS ended FROM membership m"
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
                rs.getObject("valid_to", OffsetDateTime.class),
                limitedTo(rs.getString("scope")),
                assessments(rs.getString("scope")),
                rs.getBoolean("ended")))
        .list();
  }

  /** The products a scope is limited to, for display; null = all products. */
  private List<UUID> limitedTo(String scopeJson) {
    JsonNode scope = json.readTree(scopeJson);
    return "tenant".equals(scope.path("type").asString(""))
        ? null
        : ids(scope, "products", "productIds").stream().sorted().toList();
  }

  /** The single assessments a scope is limited to, for display; null = no such limit. */
  private List<UUID> assessments(String scopeJson) {
    JsonNode scope = json.readTree(scopeJson);
    return "assessments".equals(scope.path("type").asString(""))
        ? ids(scope, "assessments", "assessmentIds").stream().sorted().toList()
        : null;
  }

  private MembershipRef membership(java.sql.ResultSet rs) throws SQLException {
    JsonNode scope = json.readTree(rs.getString("scope"));
    boolean tenantWide = "tenant".equals(scope.path("type").asString(""));
    return new MembershipRef(
        rs.getObject("id", UUID.class),
        rs.getObject("tenant_id", UUID.class),
        strings(rs.getArray("roles")),
        tenantWide,
        ids(scope, "products", "productIds"),
        ids(scope, "assessments", "assessmentIds"));
  }

  /** What a scope of this type names; anything unexpected yields nothing (fail closed). */
  private static Set<UUID> ids(JsonNode scope, String type, String field) {
    if (!type.equals(scope.path("type").asString(""))) {
      return Set.of();
    }
    List<UUID> ids = new ArrayList<>();
    for (JsonNode id : scope.path(field)) {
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
