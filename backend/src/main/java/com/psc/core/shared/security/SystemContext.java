package com.psc.core.shared.security;

import com.psc.core.shared.persistence.UploadTenants;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Narrow system bindings for work that has no signed-in user (ADR-0010 amendment 2). The tenant
 * always comes from a server-side record, never from the caller; the bound context has no user, no
 * membership and no roles. Only {@code evidence.internal} may use this class (ArchUnit).
 */
@Component
public final class SystemContext {

  private final UploadTenants uploads;

  public SystemContext(UploadTenants uploads) {
    this.uploads = uploads;
  }

  /**
   * Runs {@code work} in the tenant recorded on the upload row. Returns empty, without running the
   * work, when the upload is unknown or its tenant is not active. Refuses to run inside an open
   * transaction, whose tenant could not change (fail closed).
   */
  public <T> Optional<T> forUpload(UUID uploadId, Supplier<T> work) {
    Objects.requireNonNull(uploadId, "uploadId");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a system binding cannot start inside a transaction");
    }
    Optional<UUID> tenant = uploads.tenantOf(uploadId);
    if (tenant.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        Objects.requireNonNull(TenantContextHolder.callInTenant(tenant.get(), work), "result"));
  }
}
