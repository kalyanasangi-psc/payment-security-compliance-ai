package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.internal.persistence.PackQueries;
import com.psc.pack.rules.RulesRuntime;
import com.psc.pack.semver.Semver;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link PackCatalogue} over the registry tables. Every version, rule or requirement served is of a
 * version that passed {@link PackIntegrity} (ADR-0033 amendment 2).
 */
@Service
class PackCatalogueService implements PackCatalogue {

  private final PackQueries queries;
  private final PackIntegrity integrity;

  PackCatalogueService(PackQueries queries, PackIntegrity integrity) {
    this.queries = queries;
    this.integrity = integrity;
  }

  private static boolean shipped(PackQueries.Runtime registered) {
    try {
      RulesRuntime runtime = RulesRuntime.forVersion(registered.version());
      return runtime.libraryDigest().equals(registered.libraryDigest())
          && runtime.factSchemaDigest().equals(registered.factSchemaDigest());
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private Optional<PackVersion> verified(Optional<PackVersion> version) {
    version.ifPresent(v -> integrity.require(v.versionId()));
    return version;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean entitled(String packId) {
    return queries.entitled(packId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> published(String packId) {
    return verified(queries.publishedVersion(packId));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> version(UUID versionId) {
    return verified(queries.version(versionId));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Pinned> pinned(UUID versionId) {
    return queries.version(versionId).map(this::checked);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Pinned> publishedOrBroken(String packId) {
    return queries.publishedVersion(packId).map(this::checked);
  }

  private Pinned checked(PackVersion version) {
    return new Pinned(version, !integrity.verifies(version.versionId()));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> version(String packId, String packVersion) {
    return verified(queries.version(packId, packVersion));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Rule> rules(UUID packVersionId, String requirementId, String ruleType) {
    integrity.require(packVersionId);
    return queries.rules(packVersionId, requirementId, ruleType);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Rule> rules(UUID packVersionId, String requirementId) {
    integrity.require(packVersionId);
    return queries.rules(packVersionId, requirementId, null);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Requirement> requirements(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.requirements(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Requirement> requirement(UUID packVersionId, String requirementId) {
    integrity.require(packVersionId);
    return queries.requirement(packVersionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<ScopeCategory> scopeCategories(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.scopeCategories(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, String> scopeCategoryLabels(UUID packVersionId) {
    return integrity.verifies(packVersionId)
        ? queries.scopeCategories(packVersionId).stream()
            // A pack from before the SDK checked it may list one twice; such a one is never stored.
            .collect(Collectors.toMap(ScopeCategory::categoryId, ScopeCategory::label, (a, b) -> a))
        : Map.of();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, String> titles(UUID packVersionId) {
    return integrity.verifies(packVersionId) ? queries.titles(packVersionId) : Map.of();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> permittedText(UUID packVersionId, String requirementId) {
    integrity.require(packVersionId);
    return queries.permittedText(packVersionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean fullTextPermitted(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.fullTextPermitted(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<EvidenceDefinition> evidenceDefinitions(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.evidenceDefinitions(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<TestDefinition> testDefinitions(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.testDefinitions(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public DiscoveryQuestions discovery(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.discovery(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Rule> rulesOfType(UUID packVersionId, String ruleType) {
    integrity.require(packVersionId);
    return queries.rules(packVersionId, null, ruleType);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public ReportBasis reportBasis(UUID packVersionId) {
    integrity.require(packVersionId);
    return queries.reportBasis(packVersionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean requirementExists(UUID packVersionId, String requirementId) {
    integrity.require(packVersionId);
    return queries.requirementExists(packVersionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> runtimeFor(PackVersion version) {
    // Only runtimes Core ships, with the registered digests (registered rows are not signed
    // content; security review of the M6 follow-up, L6).
    return queries.runtimes().stream()
        .filter(PackCatalogueService::shipped)
        .map(PackQueries.Runtime::version)
        .filter(v -> Semver.satisfies(v, version.rulesRuntimeRange()))
        .max(Comparator.comparing(Semver::parse));
  }
}
