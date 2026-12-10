package com.psc.core.agentrun.internal;

import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * The AI runtime port (1.6b). Outside the local and test profiles it is always the HTTP client
 * ({@link HttpAgentRuntime}) and Core refuses to start without its URL, stores, store passwords and
 * the AI service certificate thumbprint. In local and test it is the {@link RecordingAgentRuntime}
 * unless {@code psc.agent-runtime.url} is set, which selects the HTTP client there too.
 */
@Configuration(proxyBeanMethods = false)
class AgentRuntimeConfig {

  static final String URL = "psc.agent-runtime.url";
  private static final Profiles LOCAL_OR_TEST = Profiles.of("local | test");

  @Bean
  @Conditional(RecordingSelected.class)
  RecordingAgentRuntime recordingAgentRuntime(
      @Value("${psc.agent-runtime.certificate-thumbprint:}") String thumbprint) {
    return new RecordingAgentRuntime(thumbprint);
  }

  @Bean
  @Conditional(HttpSelected.class)
  HttpAgentRuntime httpAgentRuntime(
      Environment environment,
      @Value("${psc.agent-runtime.url:}") String url,
      @Value("${psc.agent-runtime.key-store:}") String keyStore,
      @Value("${psc.agent-runtime.key-store-password:}") String keyStorePassword,
      @Value("${psc.agent-runtime.trust-store:}") String trustStore,
      @Value("${psc.agent-runtime.trust-store-password:}") String trustStorePassword,
      @Value("${psc.agent-runtime.certificate-thumbprint:}") String thumbprint,
      @Value("${psc.agent-runtime.connect-timeout:PT2S}") String connectTimeout,
      @Value("${psc.agent-runtime.request-timeout:PT5S}") String requestTimeout) {
    if (url.isBlank()) {
      throw new IllegalStateException(URL + " is required outside the local and test profiles");
    }
    if (!environment.acceptsProfiles(LOCAL_OR_TEST)
        && (keyStorePassword.isBlank() || trustStorePassword.isBlank())) {
      throw new IllegalStateException(
          "psc.agent-runtime key-store and trust-store passwords are required outside local and"
              + " test");
    }
    URI base;
    try {
      base = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(URL + " is not a valid URL", e);
    }
    return new HttpAgentRuntime(
        new HttpAgentRuntime.Settings(
            base,
            keyStore,
            keyStorePassword,
            trustStore,
            trustStorePassword,
            thumbprint,
            duration(connectTimeout, "connect-timeout"),
            duration(requestTimeout, "request-timeout")));
  }

  private static Duration duration(String value, String name) {
    try {
      return Duration.parse(value);
    } catch (java.time.format.DateTimeParseException e) {
      throw new IllegalStateException(
          "psc.agent-runtime." + name + " is not an ISO-8601 duration", e);
    }
  }

  private static boolean httpSelected(ConditionContext context) {
    Environment environment = context.getEnvironment();
    String url = environment.getProperty(URL, "");
    return !url.isBlank() || !environment.acceptsProfiles(LOCAL_OR_TEST);
  }

  /** The HTTP client: always outside local/test; in local/test only when its URL is set. */
  static final class HttpSelected implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return httpSelected(context);
    }
  }

  /** The recording runtime: local/test without an AI service URL. */
  static final class RecordingSelected implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return !httpSelected(context);
    }
  }
}
