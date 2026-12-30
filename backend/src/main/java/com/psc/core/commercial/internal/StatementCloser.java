package com.psc.core.commercial.internal;

import com.psc.core.commercial.internal.persistence.PlanStore;
import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import com.psc.core.shared.events.EventScheduler;
import java.util.Set;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Closes the months of companies with a plan, shortly after each month has ended. */
@Component
class StatementCloser implements EventConsumer {

  private static final int BATCH = 500;

  private final PlanService plans;
  private final PlanStore store;

  StatementCloser(PlanService plans, PlanStore store) {
    this.plans = plans;
    this.store = store;
  }

  /** One batch an hour: a company that is announced twice is closed once. */
  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.statements.initial-delay:PT3M}",
      fixedDelayString = "${psc.statements.interval:PT1H}")
  void announce() {
    store.announceDue(BATCH);
  }

  @Override
  public String name() {
    return "statements";
  }

  @Override
  public Set<String> eventTypes() {
    return Set.of("statement.due");
  }

  @Override
  public void handle(EventEnvelope event) {
    plans.closeMonths();
  }
}
