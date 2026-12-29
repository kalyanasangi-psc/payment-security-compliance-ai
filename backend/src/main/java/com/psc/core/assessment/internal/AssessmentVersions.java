package com.psc.core.assessment.internal;

import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.transition.VersionLookup;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link VersionLookup} for the transition module (tenant-scoped by RLS). */
@Component
class AssessmentVersions implements VersionLookup {

  private final AssessmentStore store;

  AssessmentVersions(AssessmentStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<VersionContext> current(UUID assessmentId) {
    return store.current(assessmentId).map(AssessmentVersions::context);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<VersionContext> byId(UUID versionId) {
    return store.byVersionId(versionId).map(AssessmentVersions::context);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockShared(UUID versionId) {
    return store.lockVersionShared(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockForFacts(UUID versionId) {
    return store.lockVersionForFacts(versionId);
  }

  static VersionContext context(VersionRow row) {
    return new VersionContext(
        row.assessmentId(),
        row.versionId(),
        row.versionNo(),
        row.productId(),
        row.lifecycleState(),
        row.immutable(),
        row.packVersionId(),
        row.rulesRuntime(),
        row.rowVersion());
  }
}
