package com.psc.core.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * Database failures as problems (increment 1.7 L1): Spring's default translator leaves a lock
 * timeout (55P03) uncategorized; it must still answer 409 {@code CONCURRENT_UPDATE}, while other
 * database failures, a statement timeout (57014) included, stay 500 without internal detail.
 */
class ProblemHandlerDatabaseTest {

  private final ProblemHandler handler = new ProblemHandler();

  @Test
  void lockTimeoutIsAConflictTheClientRetries() {
    ResponseEntity<ProblemDetail> response = handler.database(failure("55P03"));
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getBody().getProperties()).containsEntry("code", "CONCURRENT_UPDATE");
  }

  @Test
  void statementTimeoutAndOtherFailuresStayInternalErrors() {
    for (String state : new String[] {"57014", "42501", null}) {
      ResponseEntity<ProblemDetail> response = handler.database(failure(state));
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
      assertThat(response.getBody().getProperties()).containsEntry("code", "INTERNAL_ERROR");
      assertThat(response.getBody().getDetail()).doesNotContain("SELECT");
    }
  }

  private static UncategorizedSQLException failure(String state) {
    return new UncategorizedSQLException(
        "StatementCallback", "SELECT 1", new SQLException("canceling statement", state));
  }
}
