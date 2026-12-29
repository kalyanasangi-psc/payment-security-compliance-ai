package com.psc.core.assessment.internal;

import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.commercial.Metered;
import com.psc.core.commercial.Quota;
import org.springframework.stereotype.Component;

/** The assessments that are not closed. */
@Component
class AssessmentMeter implements Metered {

  private final AssessmentStore store;

  AssessmentMeter(AssessmentStore store) {
    this.store = store;
  }

  @Override
  public Quota quota() {
    return Quota.ASSESSMENTS;
  }

  @Override
  public long used() {
    return store.countOpen();
  }
}
