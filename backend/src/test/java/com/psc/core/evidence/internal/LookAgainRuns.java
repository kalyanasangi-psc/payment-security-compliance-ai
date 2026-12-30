package com.psc.core.evidence.internal;

import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.shared.events.EventDispatcher;
import com.psc.core.support.Fixtures;
import org.springframework.stereotype.Component;

/** Runs the daily look and delivers its events, without waiting for the schedules. */
@Component
public class LookAgainRuns {

  private final LookAgainWatch watch;
  private final EventDispatcher dispatcher;
  private final NotificationRuns notices;

  LookAgainRuns(LookAgainWatch watch, EventDispatcher dispatcher, NotificationRuns notices) {
    this.watch = watch;
    this.dispatcher = dispatcher;
    this.notices = notices;
  }

  /** A day later: every assessment is due again. */
  public void aDayLater() {
    Fixtures.exec("UPDATE psc.assessment_watch SET looked_at = now() - interval '25 hours'");
    watch.announce();
    deliver();
  }

  public void deliver() {
    notices.events(); // relays what is in the outbox to every queue
    while (dispatcher.dispatchOnce("look-again") > 0) {
      // until the queue is empty
    }
    notices.events();
  }
}
