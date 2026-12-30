package com.psc.core.shared.security;

import com.psc.core.shared.persistence.CollectionJobTenants;
import com.psc.core.shared.persistence.EventMessageTenants;
import com.psc.core.shared.persistence.TestJobTenants;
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
 * membership and no roles. Only {@code evidence.internal}, {@code connections.internal} (collection
 * jobs, V35), {@code testing.internal} (security tests, V38) and {@code shared.events} (the event
 * consumers, V21) may use this class (ArchUnit).
 */
@Component
public final class SystemContext {

  private final UploadTenants uploads;
  private final EventMessageTenants events;
  private final CollectionJobTenants jobs;
  private final TestJobTenants tests;

  public SystemContext(
      UploadTenants uploads,
      EventMessageTenants events,
      CollectionJobTenants jobs,
      TestJobTenants tests) {
    this.uploads = uploads;
    this.events = events;
    this.jobs = jobs;
    this.tests = tests;
  }

  /**
   * Runs {@code work} in the tenant recorded on a queued domain event the caller holds (its
   * receipt). Returns empty, without running the work, when the caller no longer holds the message.
   * Refuses to run inside an open transaction (fail closed).
   */
  public <T> Optional<T> forEventMessage(
      String queue, UUID messageId, UUID receipt, Supplier<T> work) {
    Objects.requireNonNull(queue, "queue");
    Objects.requireNonNull(messageId, "messageId");
    Objects.requireNonNull(receipt, "receipt");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a system binding cannot start inside a transaction");
    }
    Optional<UUID> tenant = events.tenantOf(queue, messageId, receipt);
    if (tenant.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        Objects.requireNonNull(TenantContextHolder.callInTenant(tenant.get(), work), "result"));
  }

  /**
   * Runs {@code work} in the tenant recorded on a collection job the caller holds (its lease).
   * Returns empty, without running the work, for another lease or a tenant that is not active.
   * Refuses to run inside an open transaction (fail closed).
   */
  public <T> Optional<T> forCollectionJob(UUID jobId, UUID lease, Supplier<T> work) {
    Objects.requireNonNull(jobId, "jobId");
    Objects.requireNonNull(lease, "lease");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a system binding cannot start inside a transaction");
    }
    Optional<UUID> tenant = jobs.tenantOf(jobId, lease);
    if (tenant.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        Objects.requireNonNull(TenantContextHolder.callInTenant(tenant.get(), work), "result"));
  }

  /** The same for a security test the caller runs. */
  public <T> Optional<T> forTestJob(UUID jobId, UUID lease, Supplier<T> work) {
    Objects.requireNonNull(jobId, "jobId");
    Objects.requireNonNull(lease, "lease");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a system binding cannot start inside a transaction");
    }
    Optional<UUID> tenant = tests.tenantOf(jobId, lease);
    if (tenant.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        Objects.requireNonNull(TenantContextHolder.callInTenant(tenant.get(), work), "result"));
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
