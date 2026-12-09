package com.psc.pack.validate;

import com.psc.pack.model.Issue;
import com.psc.pack.rules.Facts;
import com.psc.pack.rules.RuleResult;
import com.psc.pack.rules.RulesRuntime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** {@code psc-pack lint} and {@code psc-pack test} over every rule of a pack. */
public final class PackChecks {

  private PackChecks() {}

  /** Rule files listed in the manifest. */
  static List<String> rulePaths(PackContent pack) {
    List<String> paths = new ArrayList<>();
    pack.manifest().path("contents").path("rules").forEach(p -> paths.add(p.asString("")));
    return paths;
  }

  public static List<Issue> lint(PackContent pack, RulesRuntime runtime) {
    List<Issue> issues = new ArrayList<>();
    for (String path : rulePaths(pack)) {
      JsonNode rule = pack.files().get(path);
      if (rule != null) {
        issues.addAll(runtime.lint(path, rule));
      }
    }
    return issues;
  }

  /** Runs every regression case; a mismatch is an issue naming the case. */
  public static List<Issue> test(PackContent pack, RulesRuntime runtime) {
    List<Issue> issues = new ArrayList<>();
    for (String path : rulePaths(pack)) {
      JsonNode rule = pack.files().get(path);
      if (rule == null) {
        continue;
      }
      for (JsonNode c : rule.path("regressionCases")) {
        RuleResult result;
        try {
          Map<String, Object> facts = Facts.fromJson(c.path("facts"));
          result = runtime.evaluate(rule, facts);
        } catch (IllegalArgumentException e) {
          issues.add(
              new Issue(
                  "REGRESSION",
                  path,
                  c.path("caseId").asString(""),
                  "invalid facts: " + e.getMessage()));
          continue;
        }
        String expected = c.path("expected").asString("");
        if (!expected.equals(result.asExpected())) {
          issues.add(
              new Issue(
                  "REGRESSION",
                  path,
                  c.path("caseId").asString(""),
                  "expected "
                      + expected
                      + " but got "
                      + result.asExpected()
                      + (result.reason() == null ? "" : " (" + result.reason() + ")")));
        }
      }
    }
    return issues;
  }
}
