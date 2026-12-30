package com.psc.core.commercial.internal;

import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.shared.events.EventDispatcher;
import org.springframework.stereotype.Component;

/** Closes due months without waiting for the schedule. */
@Component
public class StatementRuns {

  private final StatementCloser closer;
  private final EventDispatcher dispatcher;
  private final NotificationRuns events;

  StatementRuns(StatementCloser closer, EventDispatcher dispatcher, NotificationRuns events) {
    this.closer = closer;
    this.dispatcher = dispatcher;
    this.events = events;
  }

  public void close() {
    closer.announce();
    events.events();
    while (dispatcher.dispatchOnce("statements") > 0) {
      // until the queue is empty
    }
  }
}
