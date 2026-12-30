package com.psc.core.assessment.internal;

import com.psc.core.assessment.AssessmentFacts;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.identityaccess.AssessmentDirectory;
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

  AssessmentFactsService(AssessmentStore store, ProductDirectory products) {
    this.store = store;
    this.products = products;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Facts> facts(UUID versionId) {
    return store
        .byVersionId(versionId)
        .map(row -> {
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
