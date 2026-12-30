package com.psc.core.testing.internal;

import com.psc.core.evidence.CollectionOrigins.Origin;
import com.psc.core.evidence.TestOrigins;
import com.psc.core.testing.internal.persistence.TestJobStore;
import com.psc.core.testing.internal.persistence.TestPlanStore;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link TestOrigins} from the jobs. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TestJobOrigins implements TestOrigins {

  private final TestJobStore jobs;
  private final TestPlanStore plans;
  private final TestNeeds needs;

  TestJobOrigins(TestJobStore jobs, TestPlanStore plans, TestNeeds needs) {
    this.jobs = jobs;
    this.plans = plans;
    this.needs = needs;
  }

  @Override
  public Optional<Origin> of(UUID jobId) {
    // A repeated report asks again after the job has ended.
    return jobs.job(jobId)
        .filter(j -> j.resultSha256() != null)
        .map(j ->
            new Origin(
                "security_test",
                j.target() + " (" + j.testId() + ")",
                j.toolVersion(),
                true,
                j.resultSha256()));
  }

  @Override
  public void beforeSettling(UUID jobId) {
    jobs.job(jobId).ifPresent(j -> plans.lockStates(j.versionId()));
  }

  @Override
  public void settled(UUID jobId) {
    jobs.job(jobId).ifPresent(j -> needs.refresh(j.versionId()));
  }
}
