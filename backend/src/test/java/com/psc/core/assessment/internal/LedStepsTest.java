package com.psc.core.assessment.internal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LedStepsTest {

  private final AssessmentService service = mock();
  private final AssessmentStore store = mock();
  private final LedSteps steps = new LedSteps(service, store);

  private UUID current(String state) {
    UUID version = UUID.randomUUID();
    VersionRow row = mock();
    when(row.versionId()).thenReturn(version);
    when(row.lifecycleState()).thenReturn(state);
    when(store.lockCurrent(any())).thenReturn(Optional.of(row));
    return version;
  }

  /** Nobody switched AI-led on for the version that took the place of the led one. */
  @Test
  void aVersionThatTookThePlaceOfTheLedOneIsNotMoved() {
    current("created");
    UUID earlier = UUID.randomUUID();
    assertThatThrownBy(
            () -> steps.take(UUID.randomUUID(), earlier, "created", "discovery", "The step is due"))
        .hasMessageContaining("went on meanwhile");
    verifyNoInteractions(service);
  }

  @Test
  void anAssessmentThatWentOnIsNotMoved() {
    UUID version = current("discovery");
    assertThatThrownBy(
            () -> steps.take(UUID.randomUUID(), version, "created", "discovery", "The step is due"))
        .hasMessageContaining("went on meanwhile");
    verifyNoInteractions(service);
  }
}
