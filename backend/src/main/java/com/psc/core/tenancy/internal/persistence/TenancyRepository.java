package com.psc.core.tenancy.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Organizations, products and environments of the active tenant. Row-level security limits every
 * statement to the tenant; the tenant id in inserts comes from the bound context and is re-checked
 * by the policy's WITH CHECK.
 */
@Component
public class TenancyRepository implements com.psc.core.tenancy.ProductDirectory {

  @Override
  public boolean allExist(java.util.Set<UUID> productIds) {
    if (productIds.isEmpty()) {
      return true;
    }
    long found =
        jdbc.sql("SELECT count(*) FROM product WHERE id = ANY(CAST(:p AS uuid[]))")
            .param("p", productIds.toArray(UUID[]::new))
            .query(Long.class)
            .single();
    return found == productIds.size();
  }

  @Override
  public Optional<UUID> productOfEnvironment(UUID environmentId) {
    return jdbc.sql("SELECT product_id FROM environment WHERE id = :id")
        .param("id", environmentId)
        .query(UUID.class)
        .optional();
  }

  @Override
  public Optional<EnvironmentNames> names(UUID environmentId) {
    return jdbc.sql(
            "SELECT p.name, e.name, e.kind FROM environment e"
                + " JOIN product p ON p.tenant_id = e.tenant_id AND p.id = e.product_id"
                + " WHERE e.id = :id")
        .param("id", environmentId)
        .query((rs, n) -> new EnvironmentNames(rs.getString(1), rs.getString(2), rs.getString(3)))
        .optional();
  }

  @Override
  public Optional<java.util.Set<UUID>> productsOfOrganization(UUID organizationId) {
    if (!organizationExists(organizationId)) {
      return Optional.empty();
    }
    return Optional.of(
        java.util.Set.copyOf(
            jdbc.sql("SELECT id FROM product WHERE organization_id = :o")
                .param("o", organizationId)
                .query(UUID.class)
                .list()));
  }

  /** Organization row. */
  public record Organization(UUID organizationId, String name) {}

  /** Product row. */
  public record Product(UUID productId, String name) {}

  /** Environment row. */
  public record Environment(UUID environmentId, String name, String kind) {}

  private final TenantJdbc jdbc;

  TenancyRepository(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public List<Organization> organizations(UUID after, int limit) {
    return jdbc.sql(
            "SELECT id, name FROM organization WHERE (CAST(:a AS uuid) IS NULL OR id > :a)"
                + " ORDER BY id LIMIT :l")
        .param("a", after)
        .param("l", limit + 1)
        .query((rs, n) -> new Organization(rs.getObject("id", UUID.class), rs.getString("name")))
        .list();
  }

  /** Organizations that contain at least one of the given products (product-scoped members). */
  public List<Organization> organizationsFor(
      List<UUID> products, List<UUID> assessments, UUID after, int limit) {
    return jdbc.sql(
            "SELECT DISTINCT o.id, o.name FROM organization o JOIN product p"
                + " ON p.tenant_id = o.tenant_id AND p.organization_id = o.id"
                + " WHERE (p.id = ANY(CAST(:p AS uuid[])) OR EXISTS (SELECT 1 FROM assessment s"
                + "   WHERE s.tenant_id = p.tenant_id AND s.product_id = p.id"
                + "   AND s.id = ANY(CAST(:s AS uuid[])))) AND (CAST(:a AS uuid) IS NULL OR o.id > :a)"
                + " ORDER BY o.id LIMIT :l")
        .param("p", products.toArray(UUID[]::new))
        .param("s", assessments.toArray(UUID[]::new))
        .param("a", after)
        .param("l", limit + 1)
        .query((rs, n) -> new Organization(rs.getObject("id", UUID.class), rs.getString("name")))
        .list();
  }

  public boolean organizationExists(UUID organizationId) {
    return jdbc.sql("SELECT 1 FROM organization WHERE id = :id")
        .param("id", organizationId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public boolean organizationNameTaken(String name) {
    return jdbc.sql("SELECT 1 FROM organization WHERE name = :n")
        .param("n", name)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public Organization insertOrganization(String name) {
    UUID id = UUID.randomUUID();
    jdbc.sql("INSERT INTO organization (id, tenant_id, name) VALUES (:id, :t, :n)")
        .param("id", id)
        .param("t", tenantId())
        .param("n", name)
        .update();
    return new Organization(id, name);
  }

  public List<Product> products(UUID organizationId) {
    return jdbc.sql("SELECT id, name FROM product WHERE organization_id = :o ORDER BY name, id")
        .param("o", organizationId)
        .query((rs, n) -> new Product(rs.getObject("id", UUID.class), rs.getString("name")))
        .list();
  }

  public boolean productNameTaken(UUID organizationId, String name) {
    return jdbc.sql("SELECT 1 FROM product WHERE organization_id = :o AND name = :n")
        .param("o", organizationId)
        .param("n", name)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public Product insertProduct(UUID organizationId, String name) {
    UUID id = UUID.randomUUID();
    jdbc.sql("INSERT INTO product (id, tenant_id, organization_id, name) VALUES (:id, :t, :o, :n)")
        .param("id", id)
        .param("t", tenantId())
        .param("o", organizationId)
        .param("n", name)
        .update();
    return new Product(id, name);
  }

  public Optional<UUID> productExists(UUID productId) {
    return jdbc.sql("SELECT id FROM product WHERE id = :id")
        .param("id", productId)
        .query(UUID.class)
        .optional();
  }

  public List<Environment> environments(UUID productId) {
    return jdbc.sql(
            "SELECT id, name, kind FROM environment WHERE product_id = :p ORDER BY name, id")
        .param("p", productId)
        .query((rs, n) ->
            new Environment(
                rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("kind")))
        .list();
  }

  public boolean environmentNameTaken(UUID productId, String name) {
    return jdbc.sql("SELECT 1 FROM environment WHERE product_id = :p AND name = :n")
        .param("p", productId)
        .param("n", name)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public Environment insertEnvironment(UUID productId, String name, String kind) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO environment (id, tenant_id, product_id, name, kind)"
                + " VALUES (:id, :t, :p, :n, :k)")
        .param("id", id)
        .param("t", tenantId())
        .param("p", productId)
        .param("n", name)
        .param("k", kind)
        .update();
    return new Environment(id, name, kind);
  }

  private static UUID tenantId() {
    return TenantContextHolder.require().tenantId();
  }
}
