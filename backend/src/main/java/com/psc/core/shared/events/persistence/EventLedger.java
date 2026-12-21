package com.psc.core.shared.events.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import org.springframework.stereotype.Component;

/**
 * The consumers' idempotency ledger (V21), as {@code psc_app} in the tenant transaction of the
 * consumer's effect: the only event function psc_app keeps (V22).
 */
@Component
public class EventLedger {

  private final TenantJdbc jdbc;

  public EventLedger(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Records the consumer's use of a message it holds in the bound tenant's ledger (definer: the
   * message must be the tenant's and held with this receipt on the consumer's queue); false when
   * the entry exists already (the effect has committed). Must run in the effect's transaction.
   */
  public boolean recordConsumed(String consumer, ReceivedMessage message) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT record_consumed_event(:c, :e, :r)")
            .param("c", consumer)
            .param("e", message.messageId())
            .param("r", message.receipt())
            .query(Boolean.class)
            .single());
  }
}
