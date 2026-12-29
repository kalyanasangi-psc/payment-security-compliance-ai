package com.psc.core.retrieval.internal;

import com.psc.core.evidence.EvidenceContent;
import com.psc.core.evidence.EvidenceTexts;
import com.psc.core.retrieval.internal.persistence.SearchStore;
import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Makes accepted evidence searchable; an unreadable file is tried again by the dispatcher. */
@Component
class IndexConsumer implements EventConsumer {

  private final EvidenceTexts texts;
  private final SearchStore store;

  IndexConsumer(EvidenceTexts texts, SearchStore store) {
    this.texts = texts;
    this.store = store;
  }

  @Override
  public String name() {
    return "search";
  }

  @Override
  public Set<String> eventTypes() {
    return Set.of("evidence.updated");
  }

  @Override
  public void handle(EventEnvelope event) {
    try {
      texts.current(UUID.fromString(event.subjectId())).ifPresent(store::index);
    } catch (EvidenceContent.Unavailable e) {
      throw new IllegalStateException("the evidence file cannot be read now", e);
    }
  }
}
