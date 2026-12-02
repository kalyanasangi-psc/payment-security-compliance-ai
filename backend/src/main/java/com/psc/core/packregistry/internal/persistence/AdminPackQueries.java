package com.psc.core.packregistry.internal.persistence;

import com.psc.core.shared.persistence.AdminDatabase;

/** Read-only pack queries on the admin side ({@code psc_admin}, ADR-0034 §6). */
public final class AdminPackQueries {

  private AdminPackQueries() {}

  /** True when the version exists and is under advisory (the only withdrawable state). */
  public static boolean underAdvisory(AdminDatabase db, String packId, String packVersion) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT 1 FROM pack_version WHERE pack_id = :p AND pack_version = :v"
                    + " AND state = 'advisory'")
            .param("p", packId)
            .param("v", packVersion)
            .query(Integer.class)
            .optional()
            .isPresent());
  }
}
