package com.psc.core.commercial;

/** The limits of the bound tenant. */
public interface Quotas {

  /**
   * Refuses with 429 {@code QUOTA_EXCEEDED} if {@code amount} more does not fit. Until the caller's
   * transaction ends, nobody else in the tenant passes here for the same quota, so the caller
   * creates what it asked for in this transaction.
   */
  void require(Quota quota, long amount);
}
