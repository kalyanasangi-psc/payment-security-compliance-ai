package com.psc.core.transition.internal.ports;

import com.psc.core.transition.ClosureEvidence;
import com.psc.core.transition.TestRecords;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Phase 1 port implementations: there is no Core test record (Phase 4) and no closure evidence yet,
 * so every dependent guard fails closed (ADR-0025 amendment 1). Later increments replace these
 * beans; tests may override them. Evidence facts come from the evidence module since increment
 * 1.5b; verifications and run initiators from the agent-run module since 1.6a.
 */
@Configuration(proxyBeanMethods = false)
class Phase1Ports {

  @Bean
  TestRecords noTestRecordsYet() {
    return new TestRecords() {
      @Override
      public boolean requiredTestBlocked(UUID versionId, String requirementId) {
        return false;
      }

      @Override
      public Optional<UUID> blockedTest(UUID versionId, String requirementId) {
        return Optional.empty();
      }
    };
  }

  @Bean
  ClosureEvidence noClosureEvidenceYet() {
    return (versionId, requirementId) -> false;
  }
}
