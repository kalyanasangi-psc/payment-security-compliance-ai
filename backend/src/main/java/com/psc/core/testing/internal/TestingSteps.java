package com.psc.core.testing.internal;

import com.psc.core.shared.web.ApiException;
import com.psc.core.testing.internal.TestJobService.JobView;
import com.psc.core.testing.internal.TestPlanService.ProofView;
import com.psc.core.testing.internal.persistence.TestPlanStore.Authorization;
import com.psc.core.testing.internal.persistence.TestPlanStore.Proof;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What takes more than one transaction. Stopping: each permission ends in one of its own, so that
 * nothing that fails afterwards, and no other permission, brings it back. Proving: no connection to
 * the database waits for the website.
 */
@Component
class TestingSteps {

  /**
   * @param ended permissions that ended now
   * @param left permissions that could not be ended; the caller has to try again
   */
  record Stopped(int ended, int left) {}

  private static final Logger LOG = LoggerFactory.getLogger(TestingSteps.class);
  private static final int ROUNDS = 3;

  private final TestPlanService plans;
  private final TestJobService jobs;
  private final TestNeeds needs;
  private final PracticeTarget practice;
  private final JsonMapper json;
  private final TransactionTemplate own;

  TestingSteps(
      TestPlanService plans,
      TestJobService jobs,
      TestNeeds needs,
      PracticeTarget practice,
      JsonMapper json,
      PlatformTransactionManager transactionManager) {
    this.plans = plans;
    this.jobs = jobs;
    this.needs = needs;
    this.practice = practice;
    this.json = json;
    this.own = new TransactionTemplate(transactionManager);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  ProofView verifyProof(UUID proofId) {
    Proof proof = own.execute(tx -> plans.openProof(proofId));
    boolean holds = practice.holds(proof.target(), proofId, proof.challenge());
    return own.execute(tx -> plans.settleProof(proofId, holds));
  }

  Stopped revoke(UUID authorizationId) {
    UUID version = revoked(authorizationId);
    refresh(Set.of(version));
    return new Stopped(1, 0);
  }

  /** Tries again when another transaction was in the way. */
  private UUID revoked(UUID authorizationId) {
    for (int round = 1; ; round++) {
      try {
        return own.execute(tx -> plans.revoke(authorizationId));
      } catch (PessimisticLockingFailureException e) {
        if (round == ROUNDS) {
          throw e;
        }
      }
    }
  }

  JobView cancel(UUID jobId) {
    JobView cancelled = own.execute(tx -> jobs.cancel(jobId));
    UUID version = own.execute(tx -> jobs.versionOf(jobId));
    refresh(Set.of(version));
    return cancelled;
  }

  Stopped stopEverything(String body) {
    int ended = 0;
    Set<UUID> versions = new LinkedHashSet<>();
    List<Authorization> left = own.execute(tx -> plans.live());
    for (int round = 0; round < ROUNDS && !left.isEmpty(); round++) {
      for (Authorization a : left) {
        try {
          if (Boolean.TRUE.equals(own.execute(tx -> plans.stopInEmergency(a)))) {
            ended++;
            versions.add(a.versionId());
          }
        } catch (DataAccessException
            | TransactionException
            | ApiException
            | JacksonException
            | IllegalStateException
            | IllegalArgumentException
            | NoSuchElementException e) {
          LOG.warn("permission {} did not end: {}", a.id(), e.getClass().getSimpleName());
        }
      }
      left = own.execute(tx -> plans.live());
    }
    Stopped stopped = new Stopped(ended, left.size());
    own.executeWithoutResult(
        tx -> plans.recordEmergency(stopped.ended(), stopped.left(), reason(body)));
    refresh(versions);
    return stopped;
  }

  /** The states of the requirements; the lifecycle brings them up to date too if this fails. */
  private void refresh(Set<UUID> versions) {
    for (UUID version : versions) {
      try {
        own.executeWithoutResult(tx -> needs.refresh(version));
      } catch (DataAccessException
          | TransactionException
          | ApiException
          | JacksonException
          | IllegalStateException
          | IllegalArgumentException
          | NoSuchElementException e) {
        LOG.warn(
            "testing states of version {} not refreshed: {}",
            version,
            e.getClass().getSimpleName());
      }
    }
  }

  private String reason(String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    try {
      return json.readTree(body).path("reason").asString("");
    } catch (JacksonException e) {
      return null;
    }
  }
}
