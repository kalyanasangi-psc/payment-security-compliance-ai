package com.psc.core.tenancy.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.shared.web.StoredText;
import com.psc.core.tenancy.internal.persistence.TenancyRepository;
import com.psc.core.tenancy.internal.persistence.TenancyRepository.Environment;
import com.psc.core.tenancy.internal.persistence.TenancyRepository.Organization;
import com.psc.core.tenancy.internal.persistence.TenancyRepository.Product;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Organizations, products and environments (FR-TEN). Objects outside the caller's tenant or product
 * scope are reported as 404. Creating organizations and products requires a tenant-wide membership.
 */
@RestController
@RequestMapping("/api/v1")
class TenancyController {

  /** Body of createOrganization and createProduct. */
  record NamedResource(@NotBlank @Size(max = 200) String name) {}

  /** Body of createEnvironment. */
  record NewEnvironment(
      @NotBlank @Size(max = 200) String name,
      @NotNull @Pattern(regexp = "production|staging|test|development") String kind) {}

  private final TenancyRepository repository;
  private final Idempotency idempotency;
  private final AuditLog audit;

  TenancyController(TenancyRepository repository, Idempotency idempotency, AuditLog audit) {
    this.repository = repository;
    this.idempotency = idempotency;
    this.audit = audit;
  }

  @GetMapping("/organizations")
  @Authz("listOrganizations")
  @Transactional(readOnly = true)
  public Page<Organization> listOrganizations(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    int size = Cursors.limit(limit);
    UUID after = Cursors.decodeUuid(cursor).orElse(null);
    TenantContext context = TenantContextHolder.require();
    List<Organization> rows =
        context.tenantWide()
            ? repository.organizations(after, size)
            : repository.organizationsFor(
                List.copyOf(context.productScope()),
                List.copyOf(context.assessmentScope()),
                after,
                size);
    if (rows.size() > size) {
      return new Page<>(
          rows.subList(0, size), Cursors.encode(rows.get(size - 1).organizationId().toString()));
    }
    return new Page<>(rows, null);
  }

  @PostMapping("/organizations")
  @Authz("createOrganization")
  @Transactional
  public ResponseEntity<Object> createOrganization(
      @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody NamedResource body) {
    Scopes.requireTenantWide();
    StoredText.require(body.name());
    return idempotency.execute(
        "createOrganization",
        key,
        body,
        HttpStatus.CREATED,
        () -> {
          if (repository.organizationNameTaken(body.name())) {
            throw ApiException.conflict("NAME_TAKEN", "An organization with this name exists");
          }
          Organization created = repository.insertOrganization(body.name());
          audit.record(
              "createOrganization",
              AuditOutcome.SUCCESS,
              "organization",
              created.organizationId().toString(),
              Map.of());
          return created;
        });
  }

  @GetMapping("/organizations/{organizationId}/products")
  @Authz("listProducts")
  @Transactional(readOnly = true)
  public Page<Product> listProducts(@PathVariable UUID organizationId) {
    if (!repository.organizationExists(organizationId)) {
      throw ApiException.notFound();
    }
    TenantContext context = TenantContextHolder.require();
    List<Product> visible =
        repository.products(organizationId).stream()
            .filter(p -> context.canAccessProduct(p.productId()))
            .toList();
    if (visible.isEmpty() && !context.tenantWide()) {
      throw ApiException.notFound();
    }
    return new Page<>(visible, null);
  }

  @PostMapping("/organizations/{organizationId}/products")
  @Authz("createProduct")
  @Transactional
  public ResponseEntity<Object> createProduct(
      @PathVariable UUID organizationId,
      @RequestHeader("Idempotency-Key") UUID key,
      @Valid @RequestBody NamedResource body) {
    Scopes.requireTenantWide();
    if (!repository.organizationExists(organizationId)) {
      throw ApiException.notFound();
    }
    StoredText.require(body.name());
    return idempotency.execute(
        "createProduct:" + organizationId,
        key,
        body,
        HttpStatus.CREATED,
        () -> {
          if (repository.productNameTaken(organizationId, body.name())) {
            throw ApiException.conflict("NAME_TAKEN", "A product with this name exists");
          }
          Product created = repository.insertProduct(organizationId, body.name());
          audit.record(
              "createProduct",
              AuditOutcome.SUCCESS,
              "product",
              created.productId().toString(),
              Map.of("organizationId", organizationId.toString()));
          return created;
        });
  }

  @GetMapping("/products/{productId}/environments")
  @Authz("listEnvironments")
  @Transactional(readOnly = true)
  public List<Environment> listEnvironments(@PathVariable UUID productId) {
    requireVisibleProduct(productId);
    return repository.environments(productId);
  }

  @PostMapping("/products/{productId}/environments")
  @Authz("createEnvironment")
  @Transactional
  public ResponseEntity<Object> createEnvironment(
      @PathVariable UUID productId,
      @RequestHeader("Idempotency-Key") UUID key,
      @Valid @RequestBody NewEnvironment body) {
    requireVisibleProduct(productId);
    StoredText.require(body.name());
    return idempotency.execute(
        "createEnvironment:" + productId,
        key,
        body,
        HttpStatus.CREATED,
        () -> {
          if (repository.environmentNameTaken(productId, body.name())) {
            throw ApiException.conflict("NAME_TAKEN", "An environment with this name exists");
          }
          Environment created = repository.insertEnvironment(productId, body.name(), body.kind());
          audit.record(
              "createEnvironment",
              AuditOutcome.SUCCESS,
              "environment",
              created.environmentId().toString(),
              Map.of("productId", productId.toString()));
          return created;
        });
  }

  private void requireVisibleProduct(UUID productId) {
    if (!TenantContextHolder.require().canAccessProduct(productId)
        || repository.productExists(productId).isEmpty()) {
      throw ApiException.notFound();
    }
  }
}
