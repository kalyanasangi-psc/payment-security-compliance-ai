package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Map;

/**
 * Port implemented by the assessment module: what must hold before an assessment version takes a
 * step of its lifecycle. Computed from stored data only; the transition service asks for it itself
 * and records the answer with the step.
 */
public interface LifecycleConditions {

  /** One condition: {@code met}, or {@code not_met} with a code and message. */
  record Condition(String predicate, String result, String code, String message) {

    public static Condition met(String predicate) {
      return new Condition(predicate, "met", null, null);
    }

    public static Condition notMet(String predicate, String code, String message) {
      return new Condition(predicate, "not_met", code, message);
    }

    public boolean blocks() {
      return !"met".equals(result);
    }

    /** As kept in the history. */
    public Map<String, String> asMap() {
      return code == null
          ? Map.of("predicate", predicate, "result", result)
          : Map.of("predicate", predicate, "result", result, "code", code);
    }
  }

  /** At least one condition for every step, also for completion; not for a cancellation. */
  List<Condition> evaluate(VersionContext version, String to);

  /** What blocks, for people and the API. */
  static List<Map<String, String>> blocking(List<Condition> conditions) {
    return conditions.stream()
        .filter(Condition::blocks)
        .map(c -> Map.of("code", c.code(), "message", c.message()))
        .toList();
  }
}
