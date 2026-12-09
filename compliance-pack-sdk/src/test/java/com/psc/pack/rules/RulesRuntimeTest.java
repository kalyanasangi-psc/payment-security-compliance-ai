package com.psc.pack.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.pack.TestPacks;
import com.psc.pack.json.Json;
import com.psc.pack.model.Issue;
import com.psc.pack.validate.PackChecks;
import com.psc.pack.validate.PackContent;
import dev.cel.common.CelOptions;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** CEL rules runtime (ADR-0007 amendment 1; FR-RULE-02, -06; FR-APPL-03). */
class RulesRuntimeTest {

  private static final RulesRuntime RUNTIME = RulesRuntime.forVersion(RulesRuntime.CURRENT);

  private static ObjectNode rule(String logicJson, String... facts) {
    ObjectNode rule =
        (ObjectNode)
            Json.parse(
                "{\"rulesRuntime\":\">=1.0.0 <2.0.0\",\"applicabilityCondition\":\"true\",\"logic\":"
                    + logicJson
                    + "}");
    var array = rule.putArray("inputFacts");
    for (String f : facts) {
      array.add(f);
    }
    return rule;
  }

  private static Map<String, Object> facts(String json) {
    return Facts.fromJson(Json.parse(json));
  }

  @Test
  void allElevenRuleTypesAreAuthoredAndEvaluatedInTheSamplePack() throws Exception {
    PackContent pack = TestPacks.load("sds-1");
    Set<String> types = new HashSet<>();
    for (JsonNode path : pack.manifest().path("contents").path("rules")) {
      types.add(pack.files().get(path.asString()).path("ruleType").asString());
    }
    assertThat(types).hasSize(11);
    assertThat(PackChecks.test(pack, RUNTIME)).isEmpty();
    assertThat(PackChecks.test(TestPacks.load("sds-2"), RUNTIME)).isEmpty();
  }

  @Test
  void missingFactsAreNotEvaluableNeverNotApplicable() {
    ObjectNode rule =
        rule(
            "{\"kind\":\"cel\",\"expression\":\"facts.component.public ? 'applicable' : 'not_applicable'\"}",
            "component.public");
    RuleResult missing = RUNTIME.evaluate(rule, facts("{}"));
    assertThat(missing.status()).isEqualTo(RuleResult.Status.NOT_EVALUABLE);
    assertThat(missing.reason()).isEqualTo("missing_fact:component.public");
    assertThat(RUNTIME.evaluate(rule, facts("{\"component\":{\"public\":null}}")).status())
        .isEqualTo(RuleResult.Status.NOT_EVALUABLE);
    assertThat(RUNTIME.evaluate(rule, facts("{\"component\":{\"public\":false}}")).outcome())
        .isEqualTo("not_applicable");
  }

  @Test
  void applicabilityConditionFalseSkipsTheRule() {
    ObjectNode rule = rule("{\"kind\":\"cel\",\"expression\":\"'pass'\"}", "component.public");
    rule.put("applicabilityCondition", "facts.component.public == true");
    assertThat(RUNTIME.evaluate(rule, facts("{\"component\":{\"public\":false}}")).status())
        .isEqualTo(RuleResult.Status.SKIPPED);
  }

  @Test
  void unknownOutcomesAndErrorsAreNotEvaluable() {
    assertThat(
            RUNTIME
                .evaluate(rule("{\"kind\":\"cel\",\"expression\":\"'certified'\"}"), facts("{}"))
                .reason())
        .isEqualTo("invalid_outcome");
    assertThat(
            RUNTIME
                .evaluate(rule("{\"kind\":\"cel\",\"expression\":\"facts.x.y\"}"), facts("{}"))
                .reason())
        .isEqualTo("evaluation_error");
    assertThat(
            RUNTIME
                .evaluate(rule("{\"kind\":\"cel\",\"expression\":\"(((\"}"), facts("{}"))
                .reason())
        .isEqualTo("invalid_rule");
  }

  @Test
  void comprehensionsAreBounded() {
    ObjectNode rule =
        rule(
            "{\"kind\":\"cel\",\"expression\":\"facts.environment.items.all(i, i >= 0) ? 'pass' : 'fail'\"}",
            "environment.items");
    StringBuilder big = new StringBuilder("{\"environment\":{\"items\":[0");
    for (int i = 0; i < 1500; i++) {
      big.append(",1");
    }
    big.append("]}}");
    assertThat(RUNTIME.evaluate(rule, facts(big.toString())).status())
        .isEqualTo(RuleResult.Status.NOT_EVALUABLE);
    assertThat(RUNTIME.evaluate(rule, facts("{\"environment\":{\"items\":[1,2]}}")).outcome())
        .isEqualTo("pass");
  }

  @Test
  void decisionTableHitPolicies() {
    String rows =
        "[{\"when\":[\">= 3\"],\"then\":[\"fail\"]},{\"when\":[\">= 1\"],\"then\":[\"review\"]},{\"when\":[\"-\"],\"then\":[\"pass\"]}]";
    ObjectNode first =
        rule(
            "{\"kind\":\"decision_table\",\"hitPolicy\":\"first\",\"inputs\":[\"flow.count\"],\"outputs\":[\"result\"],\"rows\":"
                + rows
                + "}",
            "flow.count");
    assertThat(RUNTIME.evaluate(first, facts("{\"flow\":{\"count\":5}}")).outcome())
        .isEqualTo("fail");
    ObjectNode priority = first.deepCopy();
    ((ObjectNode) priority.path("logic")).put("hitPolicy", "priority");
    assertThat(RUNTIME.evaluate(priority, facts("{\"flow\":{\"count\":2}}")).outcome())
        .isEqualTo("review");
    ObjectNode unique = first.deepCopy();
    ((ObjectNode) unique.path("logic")).put("hitPolicy", "unique");
    assertThat(RUNTIME.evaluate(unique, facts("{\"flow\":{\"count\":5}}")).reason())
        .isEqualTo("ambiguous_rows");
    assertThat(RUNTIME.evaluate(unique, facts("{\"flow\":{\"count\":0}}")).outcome())
        .isEqualTo("pass");
  }

  @Test
  void decisionTableCellsAreLiteralTestsOnly() {
    assertThat(RulesRuntime.cellExpression("flow.x", "== true")).isEqualTo("facts.flow.x == true");
    assertThat(RulesRuntime.cellExpression("flow.x", "in ['a', 'b']"))
        .isEqualTo("facts.flow.x in ['a', 'b']");
    assertThat(RulesRuntime.cellExpression("flow.x", "-")).isNull();
    for (String bad :
        List.of("== true || true", "== facts.other", "size(x) > 1", "== 'a' && false")) {
      assertThatThrownBy(() -> RulesRuntime.cellExpression("flow.x", bad))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void lintFindsUndeclaredUnusedFactsHasMacroAndIncompleteTables() {
    List<String> undeclared =
        codes(
            RUNTIME.lint(
                "r", rule("{\"kind\":\"cel\",\"expression\":\"facts.flow.a ? 'pass' : 'fail'\"}")));
    assertThat(undeclared).contains("LINT_FACT_ACCESS");
    assertThat(
            codes(
                RUNTIME.lint("r", rule("{\"kind\":\"cel\",\"expression\":\"'pass'\"}", "flow.a"))))
        .contains("LINT_UNUSED_FACT");
    assertThat(
            codes(
                RUNTIME.lint(
                    "r",
                    rule(
                        "{\"kind\":\"cel\",\"expression\":\"has(facts.flow.a) ? 'pass' : 'not_applicable'\"}",
                        "flow.a"))))
        .contains("LINT_FACT_ACCESS");
    assertThat(
            codes(
                RUNTIME.lint(
                    "r",
                    rule(
                        "{\"kind\":\"decision_table\",\"hitPolicy\":\"first\",\"inputs\":[\"flow.a\"],\"outputs\":[\"result\"],"
                            + "\"rows\":[{\"when\":[\"== true\"],\"then\":[\"pass\"]}]}",
                        "flow.a"))))
        .contains("LINT_TABLE");
    assertThat(
            codes(
                RUNTIME.lint(
                    "r", rule("{\"kind\":\"cel\",\"expression\":\"facts.flow.a ==\"}", "flow.a"))))
        .contains("LINT_CEL");
  }

  /**
   * FR-RULE-06: a newer runtime with different behaviour leaves results of the pinned one
   * unchanged.
   */
  @Test
  void pinnedRuntimeVersionsKeepTheirResults() {
    RulesRuntime.register(
        new RulesRuntime(
            "1.1.0",
            CelOptions.current()
                .enableHeterogeneousNumericComparisons(true)
                .comprehensionMaxIterations(2)
                .build()));
    ObjectNode rule =
        rule(
            "{\"kind\":\"cel\",\"expression\":\"facts.flow.items.all(i, i > 0) ? 'pass' : 'fail'\"}",
            "flow.items");
    Map<String, Object> facts = facts("{\"flow\":{\"items\":[1,2,3]}}");
    RuleResult pinned = RulesRuntime.forVersion("1.0.0").evaluate(rule, facts);
    RuleResult newer = RulesRuntime.forVersion("1.1.0").evaluate(rule, facts);
    assertThat(pinned.outcome()).isEqualTo("pass");
    assertThat(newer.status()).isEqualTo(RuleResult.Status.NOT_EVALUABLE);
    assertThat(RulesRuntime.forVersion("1.0.0").evaluate(rule, facts)).isEqualTo(pinned);
    assertThat(RulesRuntime.forVersion("1.0.0").libraryDigest())
        .isNotEqualTo(RulesRuntime.forVersion("1.1.0").libraryDigest());
  }

  @Test
  void rulesOutsideTheRuntimeRangeAreNotEvaluated() {
    ObjectNode rule = rule("{\"kind\":\"cel\",\"expression\":\"'pass'\"}");
    rule.put("rulesRuntime", ">=2.0.0 <3.0.0");
    assertThat(RUNTIME.evaluate(rule, facts("{}")).reason()).isEqualTo("runtime_incompatible");
  }

  /**
   * Review 1.4 M3: key-existence tests and whole-namespace reads are rejected on the syntax tree.
   */
  @Test
  void lintRejectsEveryWayToTestForMissingFacts() {
    for (String expr :
        List.of(
            "has (facts.environment.flag) ? 'pass' : 'not_applicable'",
            "'flag' in facts.environment ? 'pass' : 'not_applicable'",
            "facts.environment.exists(k, k == 'flag') ? 'pass' : 'not_applicable'",
            "size(facts.environment) > 1 ? 'pass' : 'not_applicable'",
            "facts['environment']['flag'] ? 'pass' : 'fail'",
            "facts.environment['flag'] ? 'pass' : 'fail'",
            "[1].all(facts, facts > 0) ? 'pass' : 'fail'",
            "facts == {} ? 'not_applicable' : 'pass'")) {
      assertThat(
              codes(
                  RUNTIME.lint(
                      "r",
                      rule(
                          "{\"kind\":\"cel\",\"expression\":\""
                              + expr.replace("\"", "\\\"")
                              + "\"}",
                          "environment.other"))))
          .as(expr)
          .contains("LINT_FACT_ACCESS");
    }
    assertThat(
            RUNTIME.lint(
                "r",
                rule(
                    "{\"kind\":\"cel\",\"expression\":\"facts.environment.items.all(i, i > 0) ? 'pass' : 'fail'\"}",
                    "environment.items")))
        .as("comprehension over a declared fact is fine")
        .isEmpty();
  }

  /** Review 1.4 M2: decision-table inputs cannot carry CEL. */
  @Test
  void decisionTableInputsMustBeFactPaths() {
    assertThatThrownBy(() -> RulesRuntime.cellExpression("environment.a.x || true", "== true"))
        .isInstanceOf(IllegalArgumentException.class);
    ObjectNode injected =
        rule(
            "{\"kind\":\"decision_table\",\"hitPolicy\":\"first\",\"inputs\":[\"environment.a || true\"],"
                + "\"outputs\":[\"result\"],\"rows\":[{\"when\":[\"== true\"],\"then\":[\"pass\"]},{\"when\":[\"-\"],\"then\":[\"fail\"]}]}",
            "environment.a");
    assertThat(codes(RUNTIME.lint("r", injected))).contains("LINT_TABLE");
    assertThat(RUNTIME.evaluate(injected, facts("{\"environment\":{\"a\":false}}")).reason())
        .isEqualTo("invalid_rule");
  }

  /** Review 1.4 L4: comprehension iterations are capped across nesting. */
  @Test
  void nestedComprehensionsHitTheIterationCap() {
    ObjectNode rule =
        rule(
            "{\"kind\":\"cel\",\"expression\":\"facts.flow.items.all(a, facts.flow.items.all(b, a + b >= 0)) ? 'pass' : 'fail'\"}",
            "flow.items");
    StringBuilder items = new StringBuilder("{\"flow\":{\"items\":[0");
    for (int i = 0; i < 99; i++) {
      items.append(",1");
    }
    items.append("]}}");
    assertThat(RUNTIME.evaluate(rule, facts(items.toString())).status())
        .isEqualTo(RuleResult.Status.NOT_EVALUABLE);
  }

  /** Review 1.4 L2/L3/L4: integer-only, bounded, code-point-ordered facts. */
  @Test
  void factsAreIntegerOnlyBoundedAndOrdered() {
    assertThatThrownBy(() -> facts("{\"flow\":{\"score\":1.5}}"))
        .isInstanceOf(IllegalArgumentException.class);
    StringBuilder deep = new StringBuilder();
    for (int i = 0; i < 20; i++) {
      deep.append("{\"a\":");
    }
    deep.append("1").append("}".repeat(20));
    assertThatThrownBy(() -> facts(deep.toString())).isInstanceOf(IllegalArgumentException.class);
    Map<String, Object> ordered = facts("{\"b\":1,\"a\":2,\"\\ufb01\":3}");
    assertThat(ordered.keySet()).containsExactly("a", "b", "\ufb01");
  }

  private static List<String> codes(List<Issue> issues) {
    return issues.stream().map(Issue::code).toList();
  }
}
