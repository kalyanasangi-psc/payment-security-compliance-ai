package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.commercial.Metered;
import com.psc.core.commercial.Quota;
import org.springframework.stereotype.Component;

/** The AI runs working now; one that waits for a person takes no place. */
@Component
class AiRunMeter implements Metered {

  private final AiRecordStore store;

  AiRunMeter(AiRecordStore store) {
    this.store = store;
  }

  @Override
  public Quota quota() {
    return Quota.AI_RUNS;
  }

  @Override
  public long used() {
    return store.running();
  }
}
