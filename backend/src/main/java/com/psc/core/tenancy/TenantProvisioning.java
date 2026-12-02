package com.psc.core.tenancy;

import java.util.List;
import java.util.UUID;

/**
 * Public tenancy API for the admin listener (ADR-0034 §7): provisioning a tenant with its identity
 * provider, platform-verified email domains and first administrator invitation, and changing an
 * IdP's verified domains. Called only after a two-person approval.
 */
public interface TenantProvisioning {

  /** True when an IdP with this issuer and key exists (in any tenant). */
  boolean idpExists(String issuer, String idpKey);

  boolean tenantHasIdp(UUID tenantId, String idpKey);

  /**
   * The given domains that are already verified for another IdP (a verified domain belongs to one
   * IdP, review 1.3c M4). {@code tenantId}/{@code idpKey} name the IdP being changed, or are null.
   */
  List<String> domainsInUse(List<String> domains, UUID tenantId, String idpKey);

  /**
   * Creates the tenant, its IdP and a pending {@code org_admin} invitation bound to that IdP, with
   * the tenant's audit and outbox events, in one transaction, from the payload of the pending
   * {@code tenant_provision} request {@code requestId} decided by {@code approvedBy} (database
   * function {@code admin_provision_tenant}, review 1.3c M3). Must run inside the approval's admin
   * transaction. Returns the tenant id.
   */
  UUID provision(UUID requestId, UUID approvedBy, String rationale);

  /**
   * Replaces the verified domains of the IdP named by the pending {@code idp_domains_change}
   * request (audited in the tenant); false when the IdP no longer exists.
   */
  boolean changeDomains(UUID requestId, UUID approvedBy, String rationale);
}
