package com.psc.core.assessment.internal;

import com.psc.core.assessment.AssessmentFacts;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.ProfileStore;
import com.psc.core.identityaccess.AssessmentDirectory;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.tenancy.ProductDirectory;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
class AssessmentFactsService implements AssessmentFacts, AssessmentDirectory {

  private final AssessmentStore store;
  private final ProductDirectory products;
  private final PackCatalogue packs;
  private final ProfileStore profiles;

  AssessmentFactsService(
      AssessmentStore store,
      ProductDirectory products,
      PackCatalogue packs,
      ProfileStore profiles) {
    this.store = store;
    this.products = products;
    this.packs = packs;
    this.profiles = profiles;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<UUID> architecture(UUID versionId) {
    return profiles.latest(versionId).map(ProfileStore.Profile::architectureId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Facts> facts(UUID versionId) {
    return store
        .byVersionId(versionId)
        .map(row -> {
          var labels = packs.scopeCategoryLabels(row.packVersionId());
          var names = products.names(row.environmentId()).orElseThrow();
          return new Facts(
              row.name(),
              names.product(),
              names.environment(),
              names.kind(),
              row.closedReason(),
              store.liveScopeDecisions(versionId).stream()
                  .map(s ->
                      new ScopeDecision(
                          s.componentRef(),
                          s.category(),
                          s.categoryOfPack(),
                          ScopeCategoryLabels.of(s, labels),
                          s.decision(),
                          s.justification(),
                          s.approvalState(),
                          s.source()))
                  .toList());
        });
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean allExist(Set<UUID> assessmentIds) {
    return store.count(assessmentIds) == assessmentIds.size();
  }
}
