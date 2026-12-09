package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The AI runtime port: a recording implementation in local and test; elsewhere, until the 1.6b HTTP
 * client exists, a runtime that refuses every start (no run is recorded; 503).
 */
@Configuration(proxyBeanMethods = false)
class AgentRuntimeConfig {

  @Bean
  @Profile("local | test")
  RecordingAgentRuntime recordingAgentRuntime(
      @Value("${psc.agent-runtime.certificate-thumbprint:}") String thumbprint) {
    return new RecordingAgentRuntime(thumbprint);
  }

  @Bean
  @Profile("!(local | test)")
  AgentRuntime unavailableAgentRuntime() {
    return new AgentRuntime() {
      @Override
      public String certificateThumbprint() {
        throw unavailable();
      }

      @Override
      public void start(Start start) {
        throw unavailable();
      }

      @Override
      public void resume(Resume resume) {
        throw unavailable();
      }

      @Override
      public void cancel(UUID threadId) {
        // Nothing runs, so nothing to stop.
      }

      private AgentRuntimeUnavailable unavailable() {
        return new AgentRuntimeUnavailable("the AI runtime client arrives in increment 1.6b");
      }
    };
  }
}
