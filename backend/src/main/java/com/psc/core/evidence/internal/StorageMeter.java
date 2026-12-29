package com.psc.core.evidence.internal;

import com.psc.core.commercial.Metered;
import com.psc.core.commercial.Quota;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import org.springframework.stereotype.Component;

/** Accepted files and those on their way; a refused or failed one gives its room back. */
@Component
class StorageMeter implements Metered {

  private final EvidenceStore store;

  StorageMeter(EvidenceStore store) {
    this.store = store;
  }

  @Override
  public Quota quota() {
    return Quota.STORAGE;
  }

  @Override
  public long used() {
    return store.storedBytes();
  }
}
