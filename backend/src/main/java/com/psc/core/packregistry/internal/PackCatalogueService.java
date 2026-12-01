package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.internal.persistence.PackQueries;
import com.psc.pack.semver.Semver;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link PackCatalogue} over the registry tables. */
@Service
class PackCatalogueService implements PackCatalogue {

  private final PackQueries queries;

  PackCatalogueService(PackQueries queries) {
    this.queries = queries;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean entitled(String packId) {
    return queries.entitled(packId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> published(String packId) {
    return queries.publishedVersion(packId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> version(UUID versionId) {
    return queries.version(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<PackVersion> version(String packId, String packVersion) {
    return queries.version(packId, packVersion);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Rule> rules(UUID packVersionId, String requirementId, String ruleType) {
    return queries.rules(packVersionId, requirementId, ruleType);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean requirementExists(UUID packVersionId, String requirementId) {
    return queries.requirementExists(packVersionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> runtimeFor(PackVersion version) {
    return queries.runtimeVersions().stream()
        .filter(v -> Semver.satisfies(v, version.rulesRuntimeRange()))
        .max(Comparator.comparing(Semver::parse));
  }
}
