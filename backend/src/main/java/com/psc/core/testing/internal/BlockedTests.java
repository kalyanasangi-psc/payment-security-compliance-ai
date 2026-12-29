package com.psc.core.testing.internal;

import com.psc.core.testing.internal.persistence.TestPlanStore;
import com.psc.core.transition.TestRecords;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link TestRecords} from the recorded blocks. */
@Component
class BlockedTests implements TestRecords {

  private final TestPlanStore store;

  BlockedTests(TestPlanStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean requiredTestBlocked(UUID versionId, String requirementId) {
    return blockedTest(versionId, requirementId).isPresent();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<UUID> blockedTest(UUID versionId, String requirementId) {
    return store.blockedTest(versionId, requirementId);
  }
}
