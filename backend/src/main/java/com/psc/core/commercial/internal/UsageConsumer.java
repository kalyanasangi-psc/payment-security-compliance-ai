package com.psc.core.commercial.internal;

import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Looks at the limits again after something was used. */
@Component
class UsageConsumer implements EventConsumer {

  private final QuotaService quotas;

  UsageConsumer(QuotaService quotas) {
    this.quotas = quotas;
  }

  @Override
  public String name() {
    return "usage";
  }

  @Override
  public Set<String> eventTypes() {
    return Set.of("agent_run.stopped", "evidence.updated", "assessment.created", "plan.assigned");
  }

  @Override
  public void handle(EventEnvelope event) {
    quotas.watch();
  }
}
