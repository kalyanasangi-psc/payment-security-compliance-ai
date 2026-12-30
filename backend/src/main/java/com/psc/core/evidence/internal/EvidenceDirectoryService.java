package com.psc.core.evidence.internal;

import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.evidence.internal.persistence.ReadingStore;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link EvidenceDirectory} from the evidence tables. */
@Component
class EvidenceDirectoryService implements EvidenceDirectory {

  private final ReadingStore store;

  EvidenceDirectoryService(ReadingStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Item> accepted(UUID versionId) {
    return store.accepted(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public java.util.Optional<HandedIn> acceptedUpload(UUID versionId, UUID uploadId) {
    return store.acceptedUpload(versionId, uploadId);
  }
}
