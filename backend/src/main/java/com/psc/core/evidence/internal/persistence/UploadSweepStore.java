package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The sweep's database functions (V25, ADR-0010 amendment 10). They work across tenants without a
 * bound tenant; the database decides what is due, and this role has no other access to the rows.
 */
@Component
public class UploadSweepStore {

  /** An upload whose original and parser output are due for deletion. */
  public record DueCleanup(UUID uploadId, String objectKey) {}

  /** How many deletions are due, and the age of the oldest upload not yet cleaned. */
  public record Backlog(long due, double oldestAgeSeconds) {}

  private final TenantJdbc jdbc;

  UploadSweepStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Fails uploads without an outcome 12 hours after their creation; returns the reasons. */
  public List<String> failOverdue(int batch) {
    return jdbc.sql("SELECT reason FROM fail_overdue_uploads(:b)")
        .param("b", batch)
        .query(String.class)
        .list();
  }

  /** Hands out finished uploads older than 13 hours; unconfirmed ones again after 10 minutes. */
  public List<DueCleanup> claim(int batch) {
    return jdbc.sql("SELECT upload_id, object_key FROM claim_upload_cleanups(:b)")
        .param("b", batch)
        .query((rs, n) -> new DueCleanup(rs.getObject("upload_id", UUID.class), rs.getString(2)))
        .list();
  }

  /** Records a deletion: {@code cleaned}, {@code unchanged} or a refusal code. */
  public String complete(UUID uploadId, String certificateSha256) {
    return jdbc.sql("SELECT complete_upload_cleanup(:u, :c)")
        .param("u", uploadId)
        .param("c", certificateSha256)
        .query(String.class)
        .single();
  }

  public Backlog backlog() {
    return jdbc.sql("SELECT due, oldest_age_seconds FROM evidence_cleanup_backlog()")
        .query((rs, n) -> new Backlog(rs.getLong(1), rs.getDouble(2)))
        .single();
  }
}
