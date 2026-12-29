package com.psc.core.connections.internal;

import com.psc.core.connections.internal.persistence.ConnectionStore;
import com.psc.core.connections.internal.persistence.ConnectionStore.Connection;
import com.psc.core.evidence.CollectionOrigins;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link CollectionOrigins} from the jobs. */
@Component
class JobOrigins implements CollectionOrigins {

  private final ConnectionStore store;

  JobOrigins(ConnectionStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Origin> of(UUID jobId) {
    // A repeated report asks again after the job has ended.
    return store
        .job(jobId)
        .filter(j -> j.resultSha256() != null && j.trustLevel() != null)
        .map(j -> {
          Connection c = store.connection(j.connectionId()).orElseThrow();
          return new Origin(
              c.provider(),
              c.resource() + " (" + j.capability() + ")",
              j.collectorVersion(),
              "T3_automated_scanner".equals(j.trustLevel()),
              j.resultSha256());
        });
  }
}
