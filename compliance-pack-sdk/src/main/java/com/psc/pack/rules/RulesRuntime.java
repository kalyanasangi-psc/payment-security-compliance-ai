package com.psc.pack.rules;

import com.psc.pack.json.CanonicalJson;
import com.psc.pack.model.Issue;
import com.psc.pack.semver.Semver;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelValidationResult;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import dev.cel.runtime.CelRuntimeFactory;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Versioned CEL rules runtime (ADR-0007, amendment 1). A version's configuration never changes;
 * results for a pinned version are therefore stable (FR-RULE-06). Evaluation is pure and
 * deterministic: no I/O, no custom functions, bounded iterations, expression size and parse depth.
 * Wall-clock time is never used to change a result (it would make results load-dependent).
 */
public final class RulesRuntime {

  /** Current runtime version. */
  public static final String CURRENT = "1.0.0";

  /** Outcome values a rule may produce (rule.schema.json {@code expectedResult}). */
  public static final Set<String> OUTCOMES =
      Set.of(
          "pass",
          "fail",
          "applicable",
          "not_applicable",
          "in_scope",
          "out_of_scope",
          "investigate",
          "sufficient",
          "insufficient",
          "review");

  /** Priority hit policy: the most conservative outcome wins (earliest in this list). */
  static final List<String> PRIORITY =
      List.of(
          "fail",
          "insufficient",
          "review",
          "investigate",
          "in_scope",
          "applicable",
          "out_of_scope",
          "not_applicable",
          "pass",
          "sufficient");

  /** A dotted fact path (rule.schema.json inputFacts and decision-table inputs). */
  static final Pattern FACT_PATH = Pattern.compile("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$");

  private static final String LITERAL = "(?:true|false|null|-?\\d+|'[^'\\\\]*'|\"[^\"\\\\]*\")";
  private static final Pattern CELL =
      Pattern.compile(
          "^(==|!=|<=|>=|<|>)\\s*("
              + LITERAL
              + ")$|^in\\s+(\\[\\s*(?:"
              + LITERAL
              + "(?:\\s*,\\s*"
              + LITERAL
              + ")*)?\\s*\\])$");
  private static final Map<String, RulesRuntime> VERSIONS = new ConcurrentHashMap<>();

  private final String version;
  private final CelOptions options;
  private final CelCompiler compiler;
  private final CelRuntime runtime;
  private final Map<String, CelRuntime.Program> programs = new ConcurrentHashMap<>();

  static {
    register(
        new RulesRuntime(
            CURRENT,
            CelOptions.current()
                .maxExpressionCodePointSize(8000)
                .maxParseRecursionDepth(64)
                .maxParseExpressionNodeCount(2000)
                .comprehensionMaxIterations(1000)
                .enableHeterogeneousNumericComparisons(true)
                .build()));
  }

  RulesRuntime(String version, CelOptions options) {
    this.version = version;
    this.options = options;
    this.compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .setOptions(options)
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .addVar("facts", MapType.create(SimpleType.STRING, SimpleType.DYN))
            .build();
    this.runtime = CelRuntimeFactory.plannerRuntimeBuilder().setOptions(options).build();
  }

  /**
   * Registers a runtime version (package-private: only this package and its tests add versions).
   */
  static void register(RulesRuntime runtime) {
    VERSIONS.putIfAbsent(runtime.version, runtime);
  }

  /** The runtime for an exact pinned version. */
  public static RulesRuntime forVersion(String version) {
    RulesRuntime r = VERSIONS.get(version);
    if (r == null) {
      throw new IllegalArgumentException("unknown rules runtime version " + version);
    }
    return r;
  }

  public String version() {
    return version;
  }

  /** Digest of the function library and limits (rules-runtime version entity). */
  public String libraryDigest() {
    String description = "cel-java standard functions and macros; options=" + options.toString();
    return HexFormat.of().formatHex(CanonicalJson.sha256(version + "|" + description));
  }

  /** Digest of the fact schema (namespaces available to rules). */
  public String factSchemaDigest() {
    return HexFormat.of()
        .formatHex(
            CanonicalJson.sha256(
                String.join(
                    ",", new TreeSet<>(com.psc.pack.validate.PackValidator.FACT_NAMESPACES))));
  }

  /** Evaluates a rule (rule.schema.json document) on facts. Never throws for rule content. */
  public RuleResult evaluate(JsonNode rule, Map<String, Object> facts) {
    String range = rule.path("rulesRuntime").asString("");
    try {
      if (!Semver.satisfies(version, range)) {
        return RuleResult.notEvaluable("runtime_incompatible");
      }
    } catch (IllegalArgumentException e) {
      return RuleResult.notEvaluable("runtime_incompatible");
    }
    for (JsonNode fact : rule.path("inputFacts")) {
      if (!Facts.present(facts, fact.asString(""))) {
        return RuleResult.notEvaluable("missing_fact:" + fact.asString(""));
      }
    }
    Map<String, Object> vars = Map.of("facts", facts);
    try {
      String condition = rule.path("applicabilityCondition").asString("true");
      if (!"true".equals(condition.trim()) && !Boolean.TRUE.equals(run(condition, vars))) {
        return RuleResult.skipped("applicability_condition_false");
      }
      JsonNode logic = rule.path("logic");
      Object outcome =
          "decision_table".equals(logic.path("kind").asString(""))
              ? table(logic, vars)
              : run(logic.path("expression").asString(""), vars);
      if (outcome instanceof RuleResult r) {
        return r;
      }
      if (!(outcome instanceof String s) || !OUTCOMES.contains(s)) {
        return RuleResult.notEvaluable("invalid_outcome");
      }
      return RuleResult.evaluated(s);
    } catch (CelEvaluationException e) {
      return RuleResult.notEvaluable("evaluation_error");
    } catch (CelValidationException | IllegalArgumentException e) {
      return RuleResult.notEvaluable("invalid_rule");
    }
  }

  private Object table(JsonNode logic, Map<String, Object> vars)
      throws CelEvaluationException, CelValidationException {
    List<String> inputs = new ArrayList<>();
    logic.path("inputs").forEach(i -> inputs.add(i.asString("")));
    String policy = logic.path("hitPolicy").asString("first");
    List<String> matches = new ArrayList<>();
    for (JsonNode row : logic.path("rows")) {
      boolean hit = true;
      for (int i = 0; i < inputs.size() && hit; i++) {
        String expr = cellExpression(inputs.get(i), row.path("when").path(i).asString(""));
        hit = expr == null || Boolean.TRUE.equals(run(expr, vars));
      }
      if (hit) {
        matches.add(row.path("then").path(0).asString(""));
        if ("first".equals(policy)) {
          break;
        }
      }
    }
    if (matches.isEmpty()) {
      return RuleResult.notEvaluable("no_row_matched");
    }
    return switch (policy) {
      case "unique" ->
          matches.size() == 1 ? matches.get(0) : RuleResult.notEvaluable("ambiguous_rows");
      case "priority" ->
          matches.stream().min((a, b) -> Integer.compare(rank(a), rank(b))).orElseThrow();
      default -> matches.get(0);
    };
  }

  private static int rank(String outcome) {
    int i = PRIORITY.indexOf(outcome);
    return i < 0 ? Integer.MAX_VALUE : i;
  }

  /** CEL expression for a decision-table cell; null for "-" (any value). */
  static String cellExpression(String input, String cell) {
    if (!FACT_PATH.matcher(input).matches()) {
      throw new IllegalArgumentException("invalid decision-table input");
    }
    String c = cell.trim();
    if ("-".equals(c)) {
      return null;
    }
    Matcher m = CELL.matcher(c);
    if (!m.matches()) {
      throw new IllegalArgumentException("invalid decision-table cell");
    }
    return m.group(1) != null
        ? "facts." + input + " " + m.group(1) + " " + m.group(2)
        : "facts." + input + " in " + m.group(3);
  }

  private Object run(String expression, Map<String, Object> vars)
      throws CelEvaluationException, CelValidationException {
    CelRuntime.Program program = programs.get(expression);
    if (program == null) {
      CelAbstractSyntaxTree ast = compiler.compile(expression).getAst();
      program = runtime.createProgram(ast);
      programs.put(expression, program);
    }
    return program.eval(vars);
  }

  /** {@code psc-pack lint} checks for one rule. */
  public List<Issue> lint(String file, JsonNode rule) {
    List<Issue> issues = new ArrayList<>();
    Set<String> declared = new LinkedHashSet<>();
    rule.path("inputFacts").forEach(f -> declared.add(f.asString("")));
    Set<String> used = new LinkedHashSet<>();
    List<String> expressions = new ArrayList<>();
    String condition = rule.path("applicabilityCondition").asString("true");
    expressions.add(condition);
    JsonNode logic = rule.path("logic");
    if ("decision_table".equals(logic.path("kind").asString(""))) {
      lintTable(file, logic, declared, used, expressions, issues);
    } else {
      expressions.add(logic.path("expression").asString(""));
    }
    for (String expr : expressions) {
      CelValidationResult compiled = compiler.compile(expr);
      if (compiled.hasError()) {
        issues.add(
            Issue.of(
                "LINT_CEL", file, "expression does not compile: " + compiled.getErrorString()));
        continue;
      }
      try {
        new FactAccessLint(file, declared, used, issues).check(compiled.getAst().getExpr());
      } catch (CelValidationException e) {
        issues.add(Issue.of("LINT_CEL", file, "expression does not compile"));
      }
    }
    for (String d : declared) {
      if (!used.contains(d)) {
        issues.add(Issue.of("LINT_UNUSED_FACT", file, "declared fact not used: " + d));
      }
    }
    try {
      if (!Semver.satisfies(version, rule.path("rulesRuntime").asString(""))) {
        issues.add(
            Issue.of("LINT_RUNTIME", file, "rule does not support rules runtime " + version));
      }
    } catch (IllegalArgumentException e) {
      issues.add(Issue.of("LINT_RUNTIME", file, "invalid rulesRuntime range"));
    }
    return issues;
  }

  private void lintTable(
      String file,
      JsonNode logic,
      Set<String> declared,
      Set<String> used,
      List<String> expressions,
      List<Issue> issues) {
    List<String> inputs = new ArrayList<>();
    logic.path("inputs").forEach(i -> inputs.add(i.asString("")));
    if (logic.path("outputs").size() != 1) {
      issues.add(Issue.of("LINT_TABLE", file, "decision tables have exactly one output"));
    }
    boolean catchAll = false;
    int index = 0;
    int rows = logic.path("rows").size();
    for (JsonNode row : logic.path("rows")) {
      index++;
      if (row.path("when").size() != inputs.size() || row.path("then").size() != 1) {
        issues.add(Issue.of("LINT_TABLE", file, "row " + index + " has the wrong number of cells"));
        continue;
      }
      if (!OUTCOMES.contains(row.path("then").path(0).asString(""))) {
        issues.add(Issue.of("LINT_TABLE", file, "row " + index + " has an unknown outcome"));
      }
      boolean all = true;
      for (int i = 0; i < inputs.size(); i++) {
        String cell = row.path("when").path(i).asString("");
        try {
          String expr = cellExpression(inputs.get(i), cell);
          if (expr == null) {
            continue;
          }
          all = false;
          expressions.add(expr);
        } catch (IllegalArgumentException e) {
          all = false;
          issues.add(
              Issue.of(
                  "LINT_TABLE",
                  file,
                  "row " + index + " cell " + (i + 1) + " is not a literal test"));
        }
      }
      catchAll = all && index == rows;
    }
    String policy = logic.path("hitPolicy").asString("");
    if (!"unique".equals(policy) && !catchAll) {
      issues.add(
          Issue.of("LINT_TABLE", file, "table is incomplete: the last row must match any input"));
    }
  }
}
