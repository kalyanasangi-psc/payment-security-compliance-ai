package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.identityaccess.OboToken;
import com.psc.core.support.TestCa;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The AgentRuntime failure contract: every failure of every operation surfaces as {@link
 * AgentRuntimeUnavailable} (the only exception Core's after-commit handling catches). Checked for
 * the recording runtime and the HTTP client (1.6b, details in {@link HttpAgentRuntimeTest}), plus
 * which implementation each profile gets and that Core refuses to start without the HTTP client's
 * configuration outside local and test.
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
  void theHttpRuntimeWrapsEveryFailure() {
    HttpAgentRuntimeTest.certificates();
    try (AiServiceStub refusing =
        new AiServiceStub(
            HttpAgentRuntimeTest.internalCa.server(), HttpAgentRuntimeTest.internalCa)) {
      refusing.answer(r -> AiServiceStub.Answer.json(503, "{}"));
      try (HttpAgentRuntime http =
          new HttpAgentRuntime(
              HttpAgentRuntimeTest.settings(refusing.url(), Duration.ofSeconds(2)))) {
        assertContract(http);
        assertThatThrownBy(() -> http.cancel(UUID.randomUUID()))
            .isExactlyInstanceOf(AgentRuntimeUnavailable.class);
      }
    }
  }

  // ---------- Which runtime each profile gets ----------

  private static ApplicationContextRunner runner(String... profiles) {
    HttpAgentRuntimeTest.certificates();
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withUserConfiguration(AgentRuntimeConfig.class);
  }

  private static String[] httpProperties(String password) {
    return new String[] {
      "psc.agent-runtime.url=https://ai-orchestrator.internal:8443",
      "psc.agent-runtime.key-store=" + HttpAgentRuntimeTest.keyStore,
      "psc.agent-runtime.key-store-password=" + password,
      "psc.agent-runtime.trust-store=" + HttpAgentRuntimeTest.trustStore,
      "psc.agent-runtime.trust-store-password=" + password,
      "psc.agent-runtime.certificate-thumbprint=" + HttpAgentRuntimeTest.THUMBPRINT
    };
  }

  @Test
  void localAndTestKeepTheRecordingRuntimeUnlessTheHttpClientIsConfigured() {
    runner("test")
        .run(context -> {
          assertThat(context).hasSingleBean(AgentRuntime.class);
          assertThat(context).hasSingleBean(RecordingAgentRuntime.class);
        });
    runner("local")
        .withPropertyValues(httpProperties(TestCa.STORE_PASSWORD))
        .run(context -> {
          assertThat(context).hasSingleBean(AgentRuntime.class);
          assertThat(context).hasSingleBean(HttpAgentRuntime.class);
        });
  }

  @Test
  void outsideLocalAndTestCoreRefusesToStartWithoutTheHttpClientConfiguration() {
    runner()
        .run(context ->
            assertThat(context)
                .hasFailed()
                .getFailure()
                .rootCause()
                .hasMessageContaining("psc.agent-runtime.url is required"));
    runner("prod")
        .withPropertyValues("psc.agent-runtime.url=https://ai-orchestrator.internal:8443")
        .run(context ->
            assertThat(context)
                .hasFailed()
                .getFailure()
                .rootCause()
                .hasMessageContaining("passwords are required"));
    runner("prod")
        .withPropertyValues(httpProperties(""))
        .run(context ->
            assertThat(context)
                .hasFailed()
                .getFailure()
                .rootCause()
                .hasMessageContaining("passwords are required"));
    runner("prod")
        .withPropertyValues(httpProperties(TestCa.STORE_PASSWORD))
        .withPropertyValues("psc.agent-runtime.certificate-thumbprint=")
        .run(context -> assertThat(context).hasFailed());
    runner("prod")
        .withPropertyValues(httpProperties(TestCa.STORE_PASSWORD))
        .run(context -> {
          assertThat(context).hasSingleBean(HttpAgentRuntime.class);
          assertThat(context).doesNotHaveBean(RecordingAgentRuntime.class);
        });
  }
}
