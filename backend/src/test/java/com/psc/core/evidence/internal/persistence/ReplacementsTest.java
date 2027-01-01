package com.psc.core.evidence.internal.persistence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.web.ApiException;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * Refusals of the database that Core's own checks usually come before: they happen only if somebody
 * changes the plan or the record at the same moment.
 */
class ReplacementsTest {

  private static void refusing(String reason) {
    Replacements.guarded(
        "once",
        () -> {
          throw new UncategorizedSQLException(
              "insert", null, new SQLException("ERROR: psc:" + reason));
        });
  }

  @Test
  void refusalsOfTheDatabaseHaveTheSameAnswersAsCoresOwn() {
    Map<String, String> answers =
        Map.of(
            "fieldwork_not_planned", "422 PROCEDURE_NOT_PLANNED",
            "draft_requirement", "422 UNKNOWN_REQUIREMENT",
            "fieldwork_not_author", "403 FORBIDDEN",
            "fieldwork_replaced", "409 ALREADY_REPLACED",
            "fieldwork_withdrawn", "409 ALREADY_WITHDRAWN",
            "version_immutable", "409 VERSION_IMMUTABLE");
    answers.forEach((reason, answer) ->
        assertThatThrownBy(() -> refusing(reason))
            .as(reason)
            .isInstanceOfSatisfying(
                ApiException.class,
                e ->
                    org.assertj.core.api.Assertions.assertThat(e.status().value() + " " + e.code())
                        .isEqualTo(answer)));
    assertThatThrownBy(() -> refusing("something_else"))
        .isInstanceOf(UncategorizedSQLException.class);
  }
}
