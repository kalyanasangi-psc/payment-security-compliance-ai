package com.psc.core.tenancy.internal.persistence;

import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.core.shared.web.CorrelationId;
import com.psc.core.tenancy.TenantProvisioning;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * {@link TenantProvisioning} as {@code psc_admin} (ADR-0034 §6–7): read access to tenants and IdPs
 * for checks; every write goes through the definer functions {@code admin_provision_tenant} and
 * {@code admin_change_idp_domains}, which act only for a pending two-person request (review 1.3c
 * M3).
 */
@Component
public class ProvisioningStore implements TenantProvisioning {

  private final AdminDatabase db;

  ProvisioningStore(AdminDatabase db) {
    this.db = db;
  }

  @Override
  public boolean idpExists(String issuer, String idpKey) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT 1 FROM identity_provider WHERE issuer = :i AND idp_key = :k")
            .param("i", issuer)
            .param("k", idpKey)
            .query(Integer.class)
            .optional()
            .isPresent());
  }

  @Override
  public boolean tenantHasIdp(UUID tenantId, String idpKey) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT 1 FROM identity_provider WHERE tenant_id = :t AND idp_key = :k")
            .param("t", tenantId)
            .param("k", idpKey)
            .query(Integer.class)
            .optional()
            .isPresent());
  }

  @Override
  public List<String> domainsInUse(List<String> domains, UUID tenantId, String idpKey) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT DISTINCT d FROM identity_provider, unnest(verified_domains) d"
                    + " WHERE d = ANY(CAST(:d AS text[]))"
                    + " AND NOT (tenant_id IS NOT DISTINCT FROM CAST(:t AS uuid)"
                    + " AND idp_key IS NOT DISTINCT FROM CAST(:k AS text)) ORDER BY d")
            .param("d", domains.toArray(String[]::new))
            .param("t", tenantId)
            .param("k", idpKey)
            .query(String.class)
            .list());
  }

  @Override
  public UUID provision(UUID requestId, UUID approvedBy, String rationale) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_provision_tenant(:r, :o, :why, :c)")
            .param("r", requestId)
            .param("o", approvedBy)
            .param("why", rationale)
            .param("c", CorrelationId.current())
            .query(UUID.class)
            .single());
  }

  @Override
  public boolean changeDomains(UUID requestId, UUID approvedBy, String rationale) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT admin_change_idp_domains(:r, :o, :why, :c)")
            .param("r", requestId)
            .param("o", approvedBy)
            .param("why", rationale)
            .param("c", CorrelationId.current())
            .query(UUID.class)
            .optional()
            .isPresent());
  }
}
