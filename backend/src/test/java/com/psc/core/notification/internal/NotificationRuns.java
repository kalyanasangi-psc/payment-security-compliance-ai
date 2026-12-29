package com.psc.core.notification.internal;

import com.psc.core.shared.events.EventDispatcher;
import com.psc.core.shared.events.OutboxRelay;
import org.springframework.stereotype.Component;

/** Runs the jobs the test profile switches off, on the test's own thread. */
@Component
public class NotificationRuns {

  private final OutboxRelay relay;
  private final EventDispatcher dispatcher;
  private final EmailDelivery delivery;
  private final NotificationJobs jobs;

  NotificationRuns(
      OutboxRelay relay,
      EventDispatcher dispatcher,
      EmailDelivery delivery,
      NotificationJobs jobs) {
    this.relay = relay;
    this.dispatcher = dispatcher;
    this.delivery = delivery;
    this.jobs = jobs;
  }

  /** Every event written so far reaches the notification consumer. */
  public void events() {
    while (relay.relayOnce() > 0) {}
    // A limit that was reached is an event of its own.
    while (dispatcher.dispatchOnce("usage") > 0) {}
    while (relay.relayOnce() > 0) {}
    while (dispatcher.dispatchOnce(NoticeConsumer.NAME) > 0) {}
  }

  /**
   * Every event written so far reaches the consumer. Other test classes leave evidence without a
   * file; the consumer refuses it, and it comes back later.
   */
  public void consume(String consumer) {
    while (relay.relayOnce() > 0) {}
    int received = 1;
    while (received > 0) {
      try {
        received = dispatcher.dispatchOnce(consumer);
      } catch (IllegalStateException e) {
        received = 1;
      }
    }
  }

  public void reminders() {
    jobs.remind();
  }

  public void purge() {
    jobs.purge();
  }

  public void oneBatchOfEmails() {
    delivery.deliver();
  }

  public void emails() {
    for (int i = 0; i < 20; i++) {
      delivery.deliver();
    }
  }
}
