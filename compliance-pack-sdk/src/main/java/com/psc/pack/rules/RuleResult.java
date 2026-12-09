package com.psc.pack.rules;

/**
 * Result of evaluating one rule (ADR-0007 amendment 1).
 *
 * @param status evaluated, skipped (applicability condition false) or not_evaluable
 * @param outcome the rule's result value when evaluated, otherwise null
 * @param reason why the rule was skipped or not evaluable, otherwise null
 */
public record RuleResult(Status status, String outcome, String reason) {

  /** Evaluation status. */
  public enum Status {
    EVALUATED,
    SKIPPED,
    NOT_EVALUABLE
  }

  static RuleResult evaluated(String outcome) {
    return new RuleResult(Status.EVALUATED, outcome, null);
  }

  static RuleResult skipped(String reason) {
    return new RuleResult(Status.SKIPPED, null, reason);
  }

  static RuleResult notEvaluable(String reason) {
    return new RuleResult(Status.NOT_EVALUABLE, null, reason);
  }

  /** Value compared with a regression case's {@code expected}. */
  public String asExpected() {
    return switch (status) {
      case EVALUATED -> outcome;
      case SKIPPED -> "skipped";
      case NOT_EVALUABLE -> "not_evaluable";
    };
  }
}
