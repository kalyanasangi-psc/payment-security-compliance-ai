package com.psc.core.retrieval.internal.persistence;

import com.psc.core.evidence.EvidenceTexts.Text;
import com.psc.core.retrieval.Retrieval.Guidance;
import com.psc.core.retrieval.Retrieval.Passage;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The search index (V34). Tenant by row level security, products in every query on evidence. */
@Component
public class SearchStore {

  /** What a person found, with where it is. */
  public record Hit(
      UUID organizationId,
      UUID assessmentId,
      String assessmentName,
      UUID evidenceId,
      int evidenceVersion,
      String fileName,
      int page,
      String text,
      OffsetDateTime receivedAt) {}

  /**
   * All words first, then some of them. Only all of them count when the person used quotation
   * marks, a minus or "or": they said exactly what they want.
   */
  private static final String QUERY =
      "WITH q AS (SELECT websearch_to_tsquery('english', :q) AS whole,"
          + " CASE WHEN :exact THEN websearch_to_tsquery('english', :q)"
          + " ELSE replace(plainto_tsquery('english', :q)::text, ' & ', ' | ')::tsquery END AS some)";

  private static final String ORDER =
      " (c.words @@ q.whole) DESC, ts_rank_cd(c.words, q.some, 1) DESC";

  /** Current versions of evidence in the caller's products, one passage per page. */
  private static final String FOUND =
      ", found AS (SELECT DISTINCT ON (c.evidence_version_id, c.page) c.evidence_id,"
          + " c.evidence_version_id, c.assessment_id, a.name AS assessment_name, a.product_id, v.version_no,"
          + " v.upload_id, v.created_at, c.page, c.seq, c.words @@ q.whole AS all_words,"
          + " ts_rank_cd(c.words, q.some, 1) AS rank FROM q CROSS JOIN evidence_chunk c"
          + " JOIN assessment a ON a.tenant_id = c.tenant_id AND a.id = c.assessment_id"
          + " JOIN evidence_record r ON r.tenant_id = c.tenant_id AND r.id = c.evidence_id"
          + " JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id"
          + "   AND v.version_no = r.current_version_no AND v.id = c.evidence_version_id"
          // Only a minus finds almost everything: at least one word must be there to look for.
          + " WHERE c.tenant_id = :t AND querytree(q.some) NOT IN ('', 'T') AND c.words @@ q.some"
          + "   AND (:wide OR a.product_id = ANY(:products) OR a.id = ANY(:own))"
          + "   AND (CAST(:a AS uuid) IS NULL OR c.assessment_id = CAST(:a AS uuid))";

  /** The texts are read for the best ones only. */
  private static final String BEST =
      " ORDER BY c.evidence_version_id, c.page,"
          + ORDER
          + ", c.seq), best AS (SELECT * FROM found f"
          + " ORDER BY f.all_words DESC, f.rank DESC, f.evidence_id, f.page LIMIT :n)";

  private static final String WITH_TEXT =
      " JOIN evidence_chunk x ON x.tenant_id = :t"
          + " AND x.evidence_version_id = f.evidence_version_id AND x.seq = f.seq";

  private static final String BEST_FIRST =
      " ORDER BY f.all_words DESC, f.rank DESC, f.evidence_id, f.page";

  private final TenantJdbc jdbc;

  SearchStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  // ---------- Index ----------

  /** Announces, in every tenant, evidence that is not indexed (V34 definer function). */
  @Transactional
  public int announceUnindexed(int batch) {
    return jdbc.sql("SELECT announce_unindexed_evidence(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  /**
   * Replaces what is there of the evidence; false if this version was indexed before or is no
   * longer the current one.
   */
  public boolean index(Text text) {
    UUID tenant = context().tenantId();
    // Locked: of two versions indexed at the same moment, the pieces of the current one stay.
    boolean current =
        jdbc.sql(
                "SELECT v.id = :v FROM evidence_record r JOIN evidence_version v"
                    + " ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id"
                    + " AND v.version_no = r.current_version_no WHERE r.id = :e FOR UPDATE OF r")
            .param("v", text.evidenceVersionId())
            .param("e", text.evidenceId())
            .query(Boolean.class)
            .optional()
            .orElse(false);
    if (!current) {
      return false;
    }
    jdbc.sql("DELETE FROM evidence_index_due WHERE evidence_id = :e")
        .param("e", text.evidenceId())
        .update();
    int inserted =
        jdbc.sql(
                "INSERT INTO evidence_index (tenant_id, evidence_version_id, sha256, pieces)"
                    + " VALUES (:t, :v, :s, :n) ON CONFLICT DO NOTHING")
            .param("t", tenant)
            .param("v", text.evidenceVersionId())
            .param("s", text.sha256())
            .param("n", text.pieces().size())
            .update();
    if (inserted == 0) {
      return false;
    }
    jdbc.sql("DELETE FROM evidence_chunk WHERE evidence_id = :e")
        .param("e", text.evidenceId())
        .update();
    if (!text.pieces().isEmpty()) {
      jdbc.sql(
              "INSERT INTO evidence_chunk (tenant_id, evidence_version_id, seq, assessment_id,"
                  + " evidence_id, page, text) SELECT :t, :v, p.seq, :a, :e, p.page, p.text"
                  + " FROM unnest(CAST(:pages AS integer[]), CAST(:texts AS text[]))"
                  + " WITH ORDINALITY AS p(page, text, seq)")
          .param("t", tenant)
          .param("v", text.evidenceVersionId())
          .param("a", text.assessmentId())
          .param("e", text.evidenceId())
          .param("pages", text.pieces().stream().map(p -> p.page()).toArray(Integer[]::new))
          .param("texts", text.pieces().stream().map(p -> p.text()).toArray(String[]::new))
          .update();
    }
    return true;
  }

  // ---------- Evidence ----------

  /** For a person; of one assessment, or of all the person may open. */
  public List<Hit> hits(UUID assessmentId, String query, int limit) {
    return bound(
            QUERY
                + FOUND
                + BEST
                + " SELECT f.*, x.text, u.file_name, p.organization_id FROM best f"
                + WITH_TEXT
                + " JOIN product p ON p.tenant_id = :t AND p.id = f.product_id"
                + " JOIN evidence_upload u"
                + " ON u.tenant_id = :t AND u.id = f.upload_id"
                + BEST_FIRST,
            assessmentId,
            query,
            limit)
        .query((rs, n) ->
            new Hit(
                rs.getObject("organization_id", UUID.class),
                rs.getObject("assessment_id", UUID.class),
                rs.getString("assessment_name"),
                rs.getObject("evidence_id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("file_name"),
                rs.getInt("page"),
                rs.getString("text"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  /** For an AI run on one version of an assessment. */
  public List<Passage> passages(
      UUID assessmentId, UUID versionId, Set<String> requirementIds, String query, int limit) {
    return bound(
            QUERY
                + FOUND
                + " AND v.trust_level <> 'T0_ai_generated_draft'"
                + " AND (:all OR EXISTS (SELECT 1 FROM evidence_mapping m"
                + "   WHERE m.tenant_id = v.tenant_id AND m.evidence_version_id = v.id"
                + "   AND m.version_id = :v AND m.requirement_id = ANY(:r)))"
                + BEST
                + " SELECT f.*, x.text FROM best f"
                + WITH_TEXT
                + BEST_FIRST,
            assessmentId,
            query,
            limit)
        .param("all", requirementIds.isEmpty())
        .param("v", versionId)
        .param("r", requirementIds.toArray(String[]::new))
        .query((rs, n) ->
            new Passage(
                rs.getObject("evidence_id", UUID.class),
                rs.getObject("evidence_version_id", UUID.class),
                rs.getInt("version_no"),
                rs.getInt("page"),
                rs.getString("text")))
        .list();
  }

  /** Files the caller may open that cannot be found, or not yet. */
  public int notSearchable(UUID assessmentId) {
    TenantContext context = context();
    return jdbc.sql(
            "SELECT count(*) FROM evidence_record r"
                + " JOIN assessment a ON a.tenant_id = r.tenant_id AND a.id = r.assessment_id"
                + " JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id"
                + "   AND v.version_no = r.current_version_no"
                + " LEFT JOIN evidence_index i ON i.tenant_id = v.tenant_id"
                + "   AND i.evidence_version_id = v.id"
                + " WHERE coalesce(i.pieces, 0) = 0 AND (:wide OR a.product_id = ANY(:products) OR a.id = ANY(:own))"
                + "   AND (CAST(:a AS uuid) IS NULL OR a.id = CAST(:a AS uuid))")
        .param("wide", context.tenantWide())
        .param("products", context.productScope().toArray(UUID[]::new))
        .param("own", context.assessmentScope().toArray(UUID[]::new))
        .param("a", assessmentId)
        .query(Integer.class)
        .single();
  }

  /** Three seconds a statement until the end of the transaction, which does little else. */
  public void limitTime() {
    jdbc.sql("SET LOCAL statement_timeout = '3s'").update();
  }

  private StatementSpec bound(String sql, UUID assessmentId, String query, int limit) {
    TenantContext context = context();
    return jdbc.sql(sql)
        .param("q", query)
        .param("exact", exact(query))
        .param("t", context.tenantId())
        .param("wide", context.tenantWide())
        .param("products", context.productScope().toArray(UUID[]::new))
        .param("own", context.assessmentScope().toArray(UUID[]::new))
        .param("a", assessmentId)
        .param("n", limit);
  }

  private static boolean exact(String query) {
    return query.contains("\"")
        || query.matches("(?s)(.*\\s)?-\\S.*")
        || query.matches("(?is).*\\sor\\s.*");
  }

  // ---------- Guidance ----------

  private static final String GUIDANCE =
      " c.document_id || ':' || c.section_id AS ref, c.document_title, c.document_version,"
          + " c.source, c.heading, c.text FROM ";

  public List<Guidance> guidance(
      UUID packVersionId, String requirementId, String query, int limit) {
    return jdbc.sql(
            QUERY
                + " SELECT"
                + GUIDANCE
                + "q CROSS JOIN knowledge_chunk c WHERE c.pack_version_id = :p"
                + " AND (c.words @@ q.some OR CAST(:r AS text) = ANY(c.requirement_ids))"
                + " ORDER BY coalesce(CAST(:r AS text) = ANY(c.requirement_ids), false) DESC,"
                + ORDER
                + ", c.document_id, c.section_id LIMIT :n")
        .param("q", query)
        .param("exact", exact(query))
        .param("p", packVersionId)
        .param("r", requirementId)
        .param("n", limit)
        .query(SearchStore::guidance)
        .list();
  }

  public Optional<Guidance> section(UUID packVersionId, String ref) {
    return jdbc.sql(
            "SELECT"
                + GUIDANCE
                + "knowledge_chunk c WHERE c.pack_version_id = :p"
                + " AND c.document_id || ':' || c.section_id = :r")
        .param("p", packVersionId)
        .param("r", ref)
        .query(SearchStore::guidance)
        .optional();
  }

  private static Guidance guidance(ResultSet rs, int n) throws SQLException {
    return new Guidance(
        rs.getString("ref"),
        rs.getString("document_title"),
        rs.getString("document_version"),
        rs.getString("source"),
        rs.getString("heading"),
        rs.getString("text"));
  }

  private static TenantContext context() {
    return TenantContextHolder.require();
  }
}
