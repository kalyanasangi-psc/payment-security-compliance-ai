package com.psc.core.testing.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/** Plans, proofs, permissions and blocked tests (V37), in the bound tenant. */
@Component
public class TestPlanStore {

  /** A plan with its latest revision; {@code authors} wrote any of its revisions. */
  public record Plan(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      UUID productId,
      int revision,
      String content,
      String digest,
      OffsetDateTime notAfter,
      UUID lastAuthor,
      OffsetDateTime updatedAt,
      Set<UUID> authors) {

    public Plan {
      authors = Set.copyOf(authors);
    }
  }

  public record Revision(
      UUID planId,
      int revision,
      String content,
      String digest,
      List<String> tools,
      OffsetDateTime notBefore,
      OffsetDateTime notAfter,
      UUID author) {

    public Revision {
      tools = List.copyOf(tools);
    }
  }

  public record Block(
      UUID id, String testId, List<String> requirementIds, String code, String reason) {

    public Block {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  public record Proof(
      UUID id,
      UUID productId,
      String target,
      String method,
      String challenge,
      String status,
      OffsetDateTime createdAt,
      OffsetDateTime checkedAt,
      OffsetDateTime expiresAt,
      boolean valid) {}

  public record Authorization(
      UUID id,
      UUID planId,
      UUID versionId,
      UUID productId,
      int revision,
      String digest,
      UUID documentId,
      String documentSha256,
      UUID signedBy,
      OffsetDateTime signedAt,
      OffsetDateTime validUntil,
      UUID approvedBy,
      OffsetDateTime approvedAt,
      String status,
      boolean expired) {

    public boolean live() {
      return "signed".equals(status) || "approved".equals(status);
    }
  }

  private static final String PLAN =
      "SELECT p.id, p.assessment_id, p.version_id, p.product_id, p.revision, r.content, r.digest,"
          + " r.not_after, r.author_id, r.created_at, ARRAY(SELECT DISTINCT a.author_id"
          + "   FROM security_test_plan_revision a WHERE a.tenant_id = p.tenant_id"
          + "   AND a.plan_id = p.id) AS authors FROM security_test_plan p"
          + " JOIN security_test_plan_revision r ON r.tenant_id = p.tenant_id AND r.plan_id = p.id"
          + "   AND r.revision = p.revision";

  private static final String PROOF =
      "SELECT id, product_id, target, method, challenge, status, created_at, checked_at,"
          + " expires_at, coalesce(expires_at > now(), false) AS valid FROM target_ownership_proof";

  private static final String AUTHORIZATION =
      "SELECT a.id, a.plan_id, p.version_id, p.product_id, a.revision, a.plan_digest,"
          + " a.document_upload_id, a.document_sha256, a.signed_by, a.signed_at, a.valid_until, a.approved_by,"
          + " a.approved_at, a.status, a.valid_until <= now() AS expired"
          + " FROM security_test_authorization a"
          + " JOIN security_test_plan p ON p.tenant_id = a.tenant_id AND p.id = a.plan_id";

  private final TenantJdbc jdbc;

  TestPlanStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  // ---------- Plans ----------

  public void insertPlan(UUID id, UUID assessmentId, UUID versionId, UUID productId) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO security_test_plan (id, tenant_id, assessment_id, version_id,"
                    + " product_id) VALUES (:id, :t, :a, :v, :p)")
            .param("id", id)
            .param("t", tenant())
            .param("a", assessmentId)
            .param("v", versionId)
            .param("p", productId)
            .update());
  }

  /** Also moves the plan forward and ends the permission of the earlier revision (trigger). */
  public void insertRevision(Revision r) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO security_test_plan_revision (tenant_id, plan_id, revision, content,"
                    + " digest, tool_ids, intrusive, not_before, not_after, author_id)"
                    + " VALUES (:t, :p, :r, :c, :d, :tools, false, :nb, :na, :by)")
            .param("t", tenant())
            .param("p", r.planId())
            .param("r", r.revision())
            .param("c", r.content())
            .param("d", r.digest())
            .param("tools", r.tools().toArray(String[]::new))
            .param("nb", r.notBefore())
            .param("na", r.notAfter())
            .param("by", r.author())
            .update());
  }

  public Optional<Plan> plan(UUID id) {
    return jdbc.sql(PLAN + " WHERE p.id = :id")
        .param("id", id)
        .query((rs, n) -> plan(rs))
        .optional();
  }

  /** The text of one revision. */
  public String content(UUID planId, int revision) {
    return jdbc.sql(
            "SELECT content FROM security_test_plan_revision WHERE plan_id = :p AND revision = :r")
        .param("p", planId)
        .param("r", revision)
        .query(String.class)
        .single();
  }

  public Optional<Plan> planOf(UUID versionId) {
    return jdbc.sql(PLAN + " WHERE p.version_id = :v")
        .param("v", versionId)
        .query((rs, n) -> plan(rs))
        .optional();
  }

  /** One change of a plan or its permission at a time; read the plan again afterwards. */
  public void lockPlan(UUID id) {
    jdbc.sql("SELECT id FROM security_test_plan WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(UUID.class)
        .optional();
  }

  // ---------- Blocked tests ----------

  /** One update of the testing states of a version at a time, so that none writes older ones. */
  public void lockStates(UUID versionId) {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))::text")
        .param("k", "testing-states:" + versionId)
        .query(String.class)
        .single();
  }

  public List<Block> blocks(UUID versionId) {
    return jdbc.sql(
            "SELECT id, test_id, requirement_ids, reason_code, reason FROM security_test_block"
                + " WHERE version_id = :v AND ended_at IS NULL ORDER BY test_id")
        .param("v", versionId)
        .query((rs, n) ->
            new Block(
                rs.getObject("id", UUID.class),
                rs.getString("test_id"),
                strings(rs, "requirement_ids"),
                rs.getString("reason_code"),
                rs.getString("reason")))
        .list();
  }

  /** {@code by} is null when the platform has no tool. */
  public void block(
      UUID versionId,
      String testId,
      List<String> requirements,
      String code,
      String reason,
      UUID by) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO security_test_block (id, tenant_id, version_id, test_id,"
                    + " requirement_ids, reason_code, reason, blocked_by) VALUES (:id, :t, :v, :x,"
                    + " :r, :c, :s, :by)")
            .param("id", UUID.randomUUID())
            .param("t", tenant())
            .param("v", versionId)
            .param("x", testId)
            .param("r", requirements.toArray(String[]::new))
            .param("c", code)
            .param("s", reason, java.sql.Types.VARCHAR)
            .param("by", by, java.sql.Types.OTHER)
            .update());
  }

  public void unblock(UUID blockId) {
    guarded(() ->
        jdbc.sql(
                "UPDATE security_test_block SET ended_at = now() WHERE id = :id AND ended_at IS NULL")
            .param("id", blockId)
            .update());
  }

  public Optional<UUID> blockedTest(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT id FROM security_test_block WHERE version_id = :v AND ended_at IS NULL"
                + " AND :r = ANY (requirement_ids) ORDER BY created_at, id LIMIT 1")
        .param("v", versionId)
        .param("r", requirementId)
        .query(UUID.class)
        .optional();
  }

  // ---------- Control over the target ----------

  public void insertProof(UUID id, UUID productId, String target, String challenge, UUID by) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO target_ownership_proof (id, tenant_id, product_id, target, method,"
                    + " challenge, created_by) VALUES (:id, :t, :p, :x, 'http_file', :c, :by)")
            .param("id", id)
            .param("t", tenant())
            .param("p", productId)
            .param("x", target)
            .param("c", challenge)
            .param("by", by)
            .update());
  }

  public int proofsLastHour(UUID productId) {
    return jdbc.sql(
            "SELECT count(*) FROM target_ownership_proof WHERE product_id = :p"
                + " AND created_at > now() - interval '1 hour'")
        .param("p", productId)
        .query(Integer.class)
        .single();
  }

  public Optional<Proof> proof(UUID id) {
    return jdbc.sql(PROOF + " WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> proof(rs))
        .optional();
  }

  /** Per target a valid proof if there is one, otherwise the latest. */
  public List<Proof> proofs(UUID productId, Collection<String> targets) {
    return jdbc.sql(
            "SELECT DISTINCT ON (target) * FROM ("
                + PROOF
                + " WHERE product_id = :p AND target = ANY (:x)) q"
                + " ORDER BY target, valid DESC, created_at DESC")
        .param("p", productId)
        .param("x", targets.toArray(String[]::new))
        .query((rs, n) -> proof(rs))
        .list();
  }

  public void settleProof(UUID id, boolean verified) {
    guarded(() ->
        jdbc.sql(
                "UPDATE target_ownership_proof SET status = :s, checked_at = now(),"
                    + " verified_at = CASE WHEN :ok THEN now() END,"
                    + " expires_at = CASE WHEN :ok THEN now() + interval '90 days' END"
                    + " WHERE id = :id AND status <> 'verified'")
            .param("s", verified ? "verified" : "failed")
            .param("ok", verified)
            .param("id", id)
            .update());
  }

  // ---------- Permission ----------

  public void insertAuthorization(
      UUID id, Plan plan, UUID documentId, String sha256, UUID by, OffsetDateTime validUntil) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO security_test_authorization (id, tenant_id, plan_id, revision,"
                    + " plan_digest, document_upload_id, document_sha256, signed_by, valid_until)"
                    + " VALUES (:id, :t, :p, :r, :d, :u, :s, :by, :until)")
            .param("id", id)
            .param("t", tenant())
            .param("p", plan.id())
            .param("r", plan.revision())
            .param("d", plan.digest())
            .param("u", documentId)
            .param("s", sha256)
            .param("by", by)
            .param("until", validUntil)
            .update());
  }

  public Optional<Authorization> authorization(UUID id) {
    return jdbc.sql(AUTHORIZATION + " WHERE a.id = :id")
        .param("id", id)
        .query((rs, n) -> authorization(rs))
        .optional();
  }

  /** The one that counts, otherwise the last one that ended. */
  public Optional<Authorization> latestAuthorization(UUID planId) {
    return jdbc.sql(
            AUTHORIZATION
                + " WHERE a.plan_id = :p ORDER BY a.ended_at IS NULL DESC, a.signed_at DESC, a.id"
                + " LIMIT 1")
        .param("p", planId)
        .query((rs, n) -> authorization(rs))
        .optional();
  }

  /** Every permission of the company that has not ended, in the order in which they are locked. */
  public List<Authorization> liveAuthorizations() {
    return jdbc.sql(
            AUTHORIZATION
                + " WHERE a.status IN ('signed', 'approved') ORDER BY p.version_id, a.plan_id")
        .query((rs, n) -> authorization(rs))
        .list();
  }

  public boolean approve(UUID id, UUID by) {
    return guarded(() ->
        jdbc.sql(
                "UPDATE security_test_authorization SET status = 'approved', approved_by = :by,"
                    + " approved_at = now() WHERE id = :id AND status = 'signed'")
            .param("id", id)
            .param("by", by)
            .update())
        == 1;
  }

  /** Ends a permission as {@code rejected} or {@code revoked}; false if it ended before. */
  public boolean end(UUID id, String status, UUID by) {
    return guarded(() ->
        jdbc.sql(
                "UPDATE security_test_authorization SET status = :s, ended_by = :by,"
                    + " ended_at = now() WHERE id = :id AND status IN ('signed', 'approved')")
            .param("id", id)
            .param("s", status)
            .param("by", by)
            .update())
        == 1;
  }

  private static <T> T guarded(Supplier<T> write) {
    try {
      return write.get();
    } catch (DuplicateKeyException e) {
      throw changed();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.checkViolation(e)) {
        throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
      }
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "test_plan_invalid",
            "test_authorization_invalid",
            "ownership_proof_invalid",
            "test_block_invalid" ->
            changed();
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        default -> e;
      };
    }
  }

  private static ApiException changed() {
    return ApiException.conflict("TEST_PLAN_CHANGED", "The test plan changed; load it again");
  }

  private static List<String> strings(ResultSet rs, String column) throws SQLException {
    return List.of((String[]) rs.getArray(column).getArray());
  }

  private static Plan plan(ResultSet rs) throws SQLException {
    return new Plan(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getInt("revision"),
        rs.getString("content"),
        rs.getString("digest"),
        rs.getObject("not_after", OffsetDateTime.class),
        rs.getObject("author_id", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        Set.of((UUID[]) rs.getArray("authors").getArray()));
  }

  private static Proof proof(ResultSet rs) throws SQLException {
    return new Proof(
        rs.getObject("id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getString("target"),
        rs.getString("method"),
        rs.getString("challenge"),
        rs.getString("status"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("checked_at", OffsetDateTime.class),
        rs.getObject("expires_at", OffsetDateTime.class),
        rs.getBoolean("valid"));
  }

  private static Authorization authorization(ResultSet rs) throws SQLException {
    return new Authorization(
        rs.getObject("id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getInt("revision"),
        rs.getString("plan_digest"),
        rs.getObject("document_upload_id", UUID.class),
        rs.getString("document_sha256"),
        rs.getObject("signed_by", UUID.class),
        rs.getObject("signed_at", OffsetDateTime.class),
        rs.getObject("valid_until", OffsetDateTime.class),
        rs.getObject("approved_by", UUID.class),
        rs.getObject("approved_at", OffsetDateTime.class),
        rs.getString("status"),
        rs.getBoolean("expired"));
  }
}
