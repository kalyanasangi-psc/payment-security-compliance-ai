package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.UploadSweepStore;
import com.psc.core.evidence.internal.persistence.UploadSweepStore.Backlog;
import com.psc.core.evidence.internal.persistence.UploadSweepStore.DueCleanup;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Transactions of the sweep for stuck uploads (ADR-0010 amendment 10); no tenant is bound. */
@Component
class UploadSweep {

  private final UploadSweepStore store;

  UploadSweep(UploadSweepStore store) {
    this.store = store;
  }

  @Transactional
  public List<String> failOverdue(int batch) {
    return store.failOverdue(batch);
  }

  @Transactional
  public List<DueCleanup> claim(int batch) {
    return store.claim(batch);
  }

  @Transactional
  public String complete(UUID uploadId, String certificateSha256) {
    return store.complete(uploadId, certificateSha256);
  }

  @Transactional(readOnly = true)
  public Backlog backlog() {
    return store.backlog();
  }
}
