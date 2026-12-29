package com.psc.core.testing.internal;

import com.psc.core.assessment.TestPreparation;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** What the lifecycle of an assessment asks of this module. */
@Component
class TestStates implements TestPreparation {

  private final TestNeeds needs;
  private final TestPlanService plans;

  TestStates(TestNeeds needs, TestPlanService plans) {
    this.needs = needs;
    this.plans = plans;
  }

  @Override
  public void refresh(UUID versionId) {
    needs.refresh(versionId);
  }

  @Override
  public void close(UUID versionId) {
    plans.close(versionId);
  }
}
