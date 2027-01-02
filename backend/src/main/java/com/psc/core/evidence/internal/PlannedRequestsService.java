package com.psc.core.evidence.internal;

import com.psc.core.evidence.PlannedRequests;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link PlannedRequests} over the service people use. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PlannedRequestsService implements PlannedRequests {

  /** So many in one transaction, as each locks its requirements. */
  private static final int AT_ONCE = 25;

  /** People can change it per request. */
  private static final int DAYS = 14;

  private final EvidenceRequestService requests;
  private final EvidenceRequestStore store;

  PlannedRequestsService(EvidenceRequestService requests, EvidenceRequestStore store) {
    this.requests = requests;
    this.store = store;
  }

  @Override
  public int ask(UUID assessmentId, UUID versionId) {
    return requests.askForPlanned(
        assessmentId, versionId, AT_ONCE, LocalDate.now(ZoneOffset.UTC).plusDays(DAYS));
  }

  @Override
  public int open(UUID versionId) {
    return store.unanswered(versionId);
  }
}
