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
    while (dispatcher.dispatchOnce(NoticeConsumer.NAME) > 0) {}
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
