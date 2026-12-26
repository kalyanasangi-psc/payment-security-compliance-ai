package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the Merkle batcher every {@code psc.audit.batch.interval} (default 5 minutes) as the {@code
 * psc_audit} role, through its own connection (not the application's pool or tenant context).
 * Enabled with {@code psc.audit.batch.enabled}; missing configuration fails startup, and so does
 * enabling it outside the {@code local} and {@code test} profiles. That is for good: only the
 * batcher's own role may write anchors to S3, so there {@link AuditBatchMain} runs as a workload of
 * its own (ADR-0017 amendment 5).
 */
@Component
@ConditionalOnProperty(name = "psc.audit.batch.enabled", havingValue = "true")
class AuditBatchJob {

  private static final Logger LOG = LoggerFactory.getLogger(AuditBatchJob.class);

  private final AuditBatcher batcher;

  AuditBatchJob(
      @Value("${spring.datasource.url}") String url,
      @Value("${psc.audit.db.user:psc_audit}") String user,
      @Value("${psc.audit.db.password:}") String password,
      @Value("${psc.audit.anchor-dir:}") String anchorDir,
      @Value("${psc.audit.batch.cap:100000}") int cap,
      Environment environment)
      throws IOException {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      // Local anchors are not write-once storage; elsewhere AuditBatchMain runs on its own.
      throw new IllegalStateException(
          "audit batching with local anchors is for the local and test profiles only");
    }
    if (password.isBlank() || anchorDir.isBlank()) {
      throw new IllegalStateException(
          "psc.audit.db.password and psc.audit.anchor-dir are required when batching is enabled");
    }
    this.batcher =
        new AuditBatcher(
            () -> DriverManager.getConnection(url, properties(user, password)),
            new LocalAnchorStore(Path.of(anchorDir)),
            cap);
  }

  /** Bounded connect and socket timeouts (review 1.3b L1); statement limits are set on the role. */
  static java.util.Properties properties(String user, String password) {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("user", user);
    props.setProperty("password", password);
    props.setProperty("connectTimeout", "10");
    props.setProperty("socketTimeout", "300");
    props.setProperty("ApplicationName", "psc-audit-batcher");
    return props;
  }

  AuditBatcher batcher() {
    return batcher;
  }

  @Scheduled(
      scheduler = AuditBatchScheduler.NAME,
      initialDelayString = "${psc.audit.batch.initial-delay:PT1M}",
      fixedDelayString = "${psc.audit.batch.interval:PT5M}")
  public void run() {
    try {
      AuditBatcher.Result result = batcher.runOnce();
      if (!result.created().isEmpty() || result.conflicts() > 0 || result.failures() > 0) {
        LOG.info(
            "Audit batches created={} anchored={} conflicts={} failures={}",
            result.created().size(),
            result.anchored(),
            result.conflicts(),
            result.failures());
      }
    } catch (SQLException e) {
      // The next run retries; unanchored batches are completed then (ADR-0017 amendment 1).
      LOG.error("Audit batch run failed", e);
    }
  }
}
