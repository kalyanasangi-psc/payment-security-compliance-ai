package com.psc.core.shared.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The tenant of an evidence upload, read through the definer function {@code
 * evidence_upload_tenant} (the only cross-tenant read of the evidence tables, ADR-0010 amendment
 * 2). Used only by {@code shared.security.SystemContext} (ArchUnit).
 */
@Component
public class UploadTenants {

  private final TenantJdbc jdbc;

  public UploadTenants(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The upload's tenant, or empty for an unknown upload. Runs in its own transaction. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<UUID> tenantOf(UUID uploadId) {
    return jdbc.sql("SELECT evidence_upload_tenant(:u)")
        .param("u", uploadId)
        .query(UUID.class)
        .optional();
  }
}
