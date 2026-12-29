package com.psc.core.discovery.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Chat messages and customer facts (V31), in the bound tenant under RLS. Only adds rows. */
@Component
public class DiscoveryStore {

  /** A stored message; {@code body} is encrypted. */
  public record MessageRow(
      UUID id,
      String role,
      String fact,
      String component,
      byte[] body,
      UUID authorId,
      OffsetDateTime createdAt) {}

  /** A message to store: by a person ({@code runId} null) or by a run. */
  public record NewMessage(
      UUID id,
      UUID versionId,
      String fact,
      String component,
      byte[] body,
      String dlpOutcome,
      UUID authorId,
      UUID runId) {}

  /**
   * One recorded value; {@code recordedBy} is null for what the AI inferred. {@code sourceAt} is
   * when the message it rests on was written.
   */
  public record FactRow(
      long seq,
      UUID id,
      String fact,
      String component,
      JsonNode value,
      String label,
      UUID recordedBy,
      UUID messageId,
      UUID evidenceId,
      UUID evidenceVersionId,
      Integer page,
      byte[] quote,
      OffsetDateTime sourceAt,
      OffsetDateTime createdAt) {}

  /** A value to store. */
  public record NewFact(
      UUID id,
      UUID versionId,
      String fact,
      String component,
      JsonNode value,
      UUID recordedBy,
      UUID runId,
      UUID messageId,
      UUID evidenceVersionId,
      Integer page,
      byte[] quote) {}

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  DiscoveryStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  public void insert(NewMessage m) {
    try {
      jdbc.sql(
              "INSERT INTO chat_message (id, tenant_id, version_id, role, fact, component, body,"
                  + " dlp_outcome, author_id, run_id) VALUES (:id, :t, :v, :role, :f, :c, :b, :d,"
                  + " :a, :r)")
          .param("id", m.id())
          .param("t", tenant())
          .param("v", m.versionId())
          .param("role", m.runId() == null ? "person" : "assistant")
          .param("f", m.fact())
          .param("c", m.component())
          .param("b", m.body())
          .param("d", m.dlpOutcome())
          .param("a", m.authorId())
          .param("r", m.runId())
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** The latest messages, newest first. */
  public List<MessageRow> latest(UUID versionId, int limit) {
    return jdbc.sql(
            "SELECT id, role, fact, component, body, author_id, created_at FROM chat_message"
                + " WHERE version_id = :v ORDER BY seq DESC LIMIT :n")
        .param("v", versionId)
        .param("n", limit)
        .query((rs, n) -> message(rs))
        .list();
  }

  public Optional<MessageRow> message(UUID versionId, UUID messageId) {
    return jdbc.sql(
            "SELECT id, role, fact, component, body, author_id, created_at FROM chat_message"
                + " WHERE version_id = :v AND id = :id")
        .param("v", versionId)
        .param("id", messageId)
        .query((rs, n) -> message(rs))
        .optional();
  }

  public Optional<UUID> question(UUID versionId, String fact, String component) {
    return jdbc.sql(
            "SELECT id FROM chat_message WHERE version_id = :v AND fact = :f"
                + " AND component IS NOT DISTINCT FROM CAST(:c AS text)")
        .param("v", versionId)
        .param("f", fact)
        .param("c", component)
        .query(UUID.class)
        .optional();
  }

  public long messages(UUID versionId) {
    return jdbc.sql("SELECT count(*) FROM chat_message WHERE version_id = :v")
        .param("v", versionId)
        .query(Long.class)
        .single();
  }

  public void insert(NewFact f) {
    String label =
        f.value() == null ? "unknown" : f.runId() == null ? "customer_declaration" : "ai_inference";
    try {
      jdbc.sql(
              "INSERT INTO customer_fact (id, tenant_id, version_id, fact, component, value, label,"
                  + " recorded_by, run_id, message_id, evidence_version_id, page, quote) VALUES"
                  + " (:id, :t, :v, :f, :c, CAST(:val AS jsonb), :l, :by, :run, :m, :e, :p, :q)")
          .param("id", f.id())
          .param("t", tenant())
          .param("v", f.versionId())
          .param("f", f.fact())
          .param("c", f.component())
          .param("val", f.value() == null ? null : json.writeValueAsString(f.value()))
          .param("l", label)
          .param("by", f.recordedBy())
          .param("run", f.runId())
          .param("m", f.messageId())
          .param("e", f.evidenceVersionId())
          .param("p", f.page())
          .param("q", f.quote())
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** Everything recorded for a version, oldest first. */
  public List<FactRow> facts(UUID versionId) {
    return jdbc.sql(
            "SELECT f.seq, f.id, f.fact, f.component, f.value::text AS value, f.label,"
                + " f.recorded_by, f.message_id, e.evidence_id, f.evidence_version_id, f.page,"
                + " f.quote, m.created_at AS source_at, f.created_at FROM customer_fact f"
                + " LEFT JOIN chat_message m ON m.tenant_id = f.tenant_id AND m.id = f.message_id"
                + " LEFT JOIN evidence_version e ON e.tenant_id = f.tenant_id"
                + " AND e.id = f.evidence_version_id WHERE f.version_id = :v ORDER BY f.seq")
        .param("v", versionId)
        .query((rs, n) ->
            new FactRow(
                rs.getLong("seq"),
                rs.getObject("id", UUID.class),
                rs.getString("fact"),
                rs.getString("component"),
                rs.getString("value") == null ? null : json.readTree(rs.getString("value")),
                rs.getString("label"),
                rs.getObject("recorded_by", UUID.class),
                rs.getObject("message_id", UUID.class),
                rs.getObject("evidence_id", UUID.class),
                rs.getObject("evidence_version_id", UUID.class),
                rs.getObject("page", Integer.class),
                rs.getBytes("quote"),
                rs.getObject("source_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  private static MessageRow message(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new MessageRow(
        rs.getObject("id", UUID.class),
        rs.getString("role"),
        rs.getString("fact"),
        rs.getString("component"),
        rs.getBytes("body"),
        rs.getObject("author_id", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class));
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  private static RuntimeException refusal(DataAccessException e) {
    return switch (DatabaseRefusals.reason(e).orElse("")) {
      case "version_closed", "version_immutable" ->
          ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      default -> e;
    };
  }
}
