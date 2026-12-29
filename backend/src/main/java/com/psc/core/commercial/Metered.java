package com.psc.core.commercial;

/** Implemented once per quota by the module that owns the records. */
public interface Metered {

  Quota quota();

  /**
   * How much the bound tenant uses now, over all its products; read in the caller's transaction.
   */
  long used();
}
