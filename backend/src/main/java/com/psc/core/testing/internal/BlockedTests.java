package com.psc.core.testing.internal;

import com.psc.core.testcatalogue.TestCatalogue;
import com.psc.core.testing.internal.persistence.TestJobStore;
import com.psc.core.testing.internal.persistence.TestPlanStore;
import com.psc.core.testing.internal.persistence.TestPlanStore.Plan;
import com.psc.core.transition.TestRecords;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** {@link TestRecords} from the recorded blocks and runs. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class BlockedTests implements TestRecords {

  private final TestPlanStore store;
  private final TestJobStore jobs;
  private final TestCatalogue catalogue;
  private final JsonMapper json;

  BlockedTests(TestPlanStore store, TestJobStore jobs, TestCatalogue catalogue, JsonMapper json) {
    this.store = store;
    this.jobs = jobs;
    this.catalogue = catalogue;
    this.json = json;
  }

  @Override
  public boolean requiredTestBlocked(UUID versionId, String requirementId) {
    return blockedTest(versionId, requirementId).isPresent();
  }

  @Override
  public Optional<UUID> blockedTest(UUID versionId, String requirementId) {
    return store.blockedTest(versionId, requirementId);
  }

  @Override
  public List<Retest> retests(
      VersionContext version, String requirementId, OffsetDateTime since, OffsetDateTime until) {
    List<TestCatalogue.CatalogueTest> tests =
        catalogue.tests(version.packVersionId()).stream()
            .filter(t -> t.definition().requirementIds().contains(requirementId))
            .toList();
    if (tests.isEmpty()) {
      return List.of();
    }
    Optional<Plan> permitted =
        store
            .planOf(version.versionId())
            .filter(p -> store.latestAuthorization(p.id()).filter(TestNeeds::permits).isPresent());
    return tests.stream()
        .map(t ->
            new Retest(
                t.testId(),
                t.definition().objective(),
                jobs.evidenceBetween(version.versionId(), t.testId(), since, until),
                permitted
                    .filter(
                        p -> json.readValue(p.content(), PlanContent.class).contains(t.testId()))
                    .map(Plan::id)
                    .orElse(null)))
        .toList();
  }
}
