package com.psc.core.shared.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The tenant of a collection job the caller holds, read through the definer function {@code
 * collection_job_tenant} (V35). Used only by {@code shared.security.SystemContext} (ArchUnit).
 */
@Component
public class CollectionJobTenants {

  private final TenantJdbc jdbc;

  public CollectionJobTenants(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The job's tenant, or empty for another lease. Runs in its own transaction. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<UUID> tenantOf(UUID jobId, UUID lease) {
    return jdbc.sql("SELECT t FROM collection_job_tenant(:j, :l) t WHERE t IS NOT NULL")
        .param("j", jobId)
        .param("l", lease)
        .query(UUID.class)
        .optional();
  }
}
