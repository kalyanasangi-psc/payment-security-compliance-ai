package com.psc.core.shared.dlp;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;

/**
 * Core's active logging configuration scrubs prohibited values, and new assessments pin the DLP
 * rule-set version (ADR-0010 amendment 1, ADR-0013, FR-ING-05 logs).
 */
class ScrubbedLoggingTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  @Test
  void theConsoleAppenderScrubsEveryLine() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    OutputStreamAppender<?> console = (OutputStreamAppender<?>) root.getAppender("CONSOLE");
    assertThat(console).as("the CONSOLE appender from logback-spring.xml").isNotNull();
    assertThat(console.getEncoder()).isInstanceOf(ScrubbingEncoder.class);
    ScrubbingEncoder encoder = (ScrubbingEncoder) console.getEncoder();

    LoggingEvent event =
        new LoggingEvent(
            getClass().getName(),
            root,
            Level.WARN,
            "payment for {} failed, password={}",
            new IllegalStateException("card 5555 5555 5555 4444 rejected"),
            new Object[] {"4111111111111111", "Sup3rSecret!"});
    String line = new String(encoder.encode(event), StandardCharsets.UTF_8);
    assertThat(line)
        .doesNotContain("4111111111111111")
        .doesNotContain("5555 5555 5555 4444")
        .doesNotContain("Sup3rSecret")
        .contains("[REDACTED:pan]", "[REDACTED:password]", "IllegalStateException");
  }

  @Test
  void everyAppenderScrubs() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    List<String> unscrubbed = new ArrayList<>();
    for (Logger logger : context.getLoggerList()) {
      logger
          .iteratorForAppenders()
          .forEachRemaining(appender -> {
            if (!(appender instanceof OutputStreamAppender<?> stream)
                || !(stream.getEncoder() instanceof ScrubbingEncoder)) {
              unscrubbed.add(logger.getName() + "/" + appender.getName());
            }
          });
    }
    assertThat(unscrubbed).as("appenders without the scrubbing encoder").isEmpty();
  }

  @Test
  void newAssessmentsPinTheRuleSetVersion() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts, "sds-1");
    String id = world.createAssessment(world.manager);
    assertThat(
            Fixtures.text(
                "SELECT pins ->> 'dlpRecogniserVersion' FROM psc.assessment_version"
                    + " WHERE assessment_id = ?::uuid",
                id))
        .isEqualTo(DlpRuleset.packaged().version());
  }
}
