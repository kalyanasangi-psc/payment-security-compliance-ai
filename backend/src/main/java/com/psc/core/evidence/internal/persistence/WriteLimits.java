package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.web.ApiException;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * How much people write into records that are never deleted: per person and hour in the company,
 * and per assessment version.
 */
record WriteLimits(String code, int perHour, int perVersion) {

  /**
   * Refuses one more. Until the end of the transaction nobody else writes the same kind for this
   * person or this version, so that nobody is counted too late.
   *
   * @param counts selects {@code last_hour} of the person {@code :u} and {@code of_version} of the
   *     version {@code :v}
   */
  void require(TenantJdbc jdbc, String counts, UUID by, UUID versionId) {
    // Always in this order, so that two writers never wait for each other.
    lock(jdbc, by);
    lock(jdbc, versionId);
    String refused =
        jdbc.sql(counts)
            .param("u", by)
            .param("v", versionId)
            .query((rs, n) ->
                rs.getInt("last_hour") >= perHour
                    ? "Too many were written in the last hour"
                    : rs.getInt("of_version") >= perVersion
                        ? "This assessment version has as many as it can have"
                        : "")
            .single();
    if (!refused.isEmpty()) {
      throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, code, refused);
    }
  }

  private void lock(TenantJdbc jdbc, UUID whose) {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))::text")
        .param("k", code + ":" + whose)
        .query(String.class)
        .single();
  }
}
