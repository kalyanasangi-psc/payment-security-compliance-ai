package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.identityaccess.OboToken;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The AgentRuntime failure contract: every failure of every operation surfaces as {@link
 * AgentRuntimeUnavailable} (the only exception Core's after-commit handling catches). Checked for
 * the 1.6a implementations; the 1.6b HTTP client must pass the same checks.
 */
class AgentRuntimeContractTest {

  private static final OboToken TOKEN =
      new OboToken("not-a-real-token", UUID.randomUUID().toString(), Instant.now());

  static void assertContract(AgentRuntime runtime) {
    UUID thread = UUID.randomUUID();
    assertThatThrownBy(() ->
            runtime.start(
                new AgentRuntime.Start(
                    thread, "reporting", "0.1.0", UUID.randomUUID(), Map.of(), TOKEN)))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
    assertThatThrownBy(() -> runtime.resume(new AgentRuntime.Resume(thread, Map.of(), TOKEN)))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
  }

  @Test
  void theRecordingRuntimeWrapsEveryFailure() {
    RecordingAgentRuntime recording = new RecordingAgentRuntime("");
    assertThatThrownBy(recording::certificateThumbprint)
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
    recording.failOn("start", "resume", "cancel");
    assertContract(recording);
    assertThatThrownBy(() -> recording.cancel(UUID.randomUUID()))
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class)
        .hasCauseInstanceOf(java.net.http.HttpTimeoutException.class);
  }

  @Test
  void theRuntimeOutsideLocalAndTestRefusesWithTheContractException() {
    AgentRuntime unavailable = new AgentRuntimeConfig().unavailableAgentRuntime();
    assertThatThrownBy(unavailable::certificateThumbprint)
        .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
    assertContract(unavailable);
  }
}
