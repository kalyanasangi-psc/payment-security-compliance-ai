package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.AdminDatabase;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.convert.ConversionService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.PostgreSqlJdbcIndexedSessionRepositoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * Sessions of the admin listener (review 1.3c M1): their own tables {@code ADMIN_SPRING_SESSION*},
 * reachable only by {@code psc_admin} through the admin pool, so the customer-facing role can
 * neither read operator session ids nor plant an operator principal. Deserialization uses the admin
 * allowlist (operator principal only).
 */
@Component
public class AdminSessionStore {

  static final String TABLE = "ADMIN_SPRING_SESSION";

  private final AdminDatabase db;
  private final JdbcIndexedSessionRepository repository;

  AdminSessionStore(
      AdminDatabase db,
      @Qualifier("adminSessionConversionService") ConversionService conversion,
      @Value("${psc.admin.session.idle-timeout:30m}") Duration idleTimeout) {
    this.db = db;
    this.repository = new JdbcIndexedSessionRepository(db.jdbcTemplate(), db.transactionTemplate());
    repository.setTableName(TABLE);
    repository.setDefaultMaxInactiveInterval(idleTimeout);
    repository.setConversionService(conversion);
    new PostgreSqlJdbcIndexedSessionRepositoryCustomizer().customize(repository);
  }

  public JdbcIndexedSessionRepository repository() {
    return repository;
  }

  /** Ends every session of the operator (credential reset, deactivation); returns the count. */
  public int endAll(UUID operatorId) {
    var sessions = repository.findByPrincipalName("operator:" + operatorId);
    sessions.keySet().forEach(repository::deleteById);
    return sessions.size();
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  void purgeExpired() {
    if (db.configured()) {
      repository.cleanUpExpiredSessions();
    }
  }
}
