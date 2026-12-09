package com.psc.core.transition.internal.ports;

import com.psc.core.transition.ClosureEvidence;
import com.psc.core.transition.TestRecords;
import com.psc.core.transition.Verifications;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Phase 1 port implementations: there is no verification or AI run (1.6), no Core test record
 * (Phase 4) and no closure evidence yet, so every dependent guard fails closed (ADR-0025 amendment
 * 1). Later increments replace these beans; tests may override them. Evidence facts come from the
 * evidence module since increment 1.5b.
 */
@Configuration(proxyBeanMethods = false)
class Phase1Ports {

  @Bean
  Verifications noVerificationsYet() {
    return new Verifications() {
      @Override
      public Optional<UUID> verificationFor(UUID versionId, String requirementId) {
        return Optional.empty();
      }

      @Override
      public Set<UUID> runInitiators(UUID versionId, String requirementId) {
        return Set.of();
      }
    };
  }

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
