package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.commercial.Metered;
import com.psc.core.commercial.Quota;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** What AI cost this month, with what the running ones may still use. */
@Component
class AiCostMeter implements Metered {

  private static final long MICROS = 1_000_000;

  /** One model call costs at most this part of a run: 16,000 tokens of answer and its input. */
  private static final long ONE_CALL = 8;

  private final AiRecordStore store;
  private final long perRun;

  AiCostMeter(AiRecordStore store, @Value("${psc.quota.ai-cost-usd-per-run}") long perRunUsd) {
    this.store = store;
    this.perRun = Math.multiplyExact(perRunUsd, MICROS);
  }

  /** The most one run can cost: the AI service stops it at its token budget. */
  long perRun() {
    return perRun;
  }

  @Override
  public Quota quota() {
    return Quota.AI_COST;
  }

  @Override
  public long used() {
    return store.costThisMonth(perRun, perRun / ONE_CALL);
  }
}
