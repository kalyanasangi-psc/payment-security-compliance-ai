package com.psc.pack.rules;

import com.psc.pack.model.Issue;
import dev.cel.common.ast.CelExpr;
import java.util.List;
import java.util.Set;

/**
 * Lint over the compiled CEL syntax tree (review 1.4 M3): every access to {@code facts} must be a
 * dotted select chain equal to, or extending, a declared input fact. This keeps "a missing fact is
 * never not_applicable" true: the runtime checks declared facts before evaluation, so a rule cannot
 * test for key existence ({@code has()}, {@code 'k' in facts.ns}, {@code facts['ns']}) or read a
 * whole namespace.
 */
final class FactAccessLint {

  private final String file;
  private final Set<String> declared;
  private final Set<String> used;
  private final List<Issue> issues;

  FactAccessLint(String file, Set<String> declared, Set<String> used, List<Issue> issues) {
    this.file = file;
    this.declared = declared;
    this.used = used;
    this.issues = issues;
  }

  void check(CelExpr expr) {
    switch (expr.getKind()) {
      case IDENT -> {
        if ("facts".equals(expr.ident().name())) {
          issue("facts may only be used as facts.<declared fact path>");
        }
      }
      case SELECT -> {
        if (expr.select().testOnly()) {
          issue(
              "has() is not allowed: missing facts are handled by the runtime (never not_applicable)");
          check(expr.select().operand());
          return;
        }
        String path = factPath(expr);
        if (path == null) {
          check(expr.select().operand());
          return;
        }
        String owner = declaredOwner(path);
        if (owner == null) {
          issue(
              declared.stream().anyMatch(d -> d.startsWith(path + "."))
                  ? "facts." + path + " reads a whole namespace or map; use declared fact paths"
                  : "fact used but not declared: " + path);
        } else {
          used.add(owner);
        }
      }
      case CALL -> {
        expr.call().target().ifPresent(this::check);
        expr.call().args().forEach(this::check);
      }
      case LIST -> expr.list().elements().forEach(this::check);
      case MAP ->
          expr.map()
              .entries()
              .forEach(e -> {
                check(e.key());
                check(e.value());
              });
      case STRUCT -> expr.struct().entries().forEach(e -> check(e.value()));
      case COMPREHENSION -> {
        var c = expr.comprehension();
        if ("facts".equals(c.iterVar()) || "facts".equals(c.accuVar())) {
          issue("comprehension variables must not be named facts");
        }
        check(c.iterRange());
        check(c.accuInit());
        check(c.loopCondition());
        check(c.loopStep());
        check(c.result());
      }
      default -> {}
    }
  }

  /** Dotted path of a select chain rooted at the {@code facts} identifier, or null. */
  private static String factPath(CelExpr expr) {
    if (expr.getKind() == CelExpr.ExprKind.Kind.IDENT) {
      return "facts".equals(expr.ident().name()) ? "" : null;
    }
    if (expr.getKind() != CelExpr.ExprKind.Kind.SELECT || expr.select().testOnly()) {
      return null;
    }
    String parent = factPath(expr.select().operand());
    if (parent == null) {
      return null;
    }
    return parent.isEmpty() ? expr.select().field() : parent + "." + expr.select().field();
  }

  private String declaredOwner(String path) {
    for (String d : declared) {
      if (path.equals(d) || path.startsWith(d + ".")) {
        return d;
      }
    }
    return null;
  }

  private void issue(String message) {
    issues.add(Issue.of("LINT_FACT_ACCESS", file, message));
  }
}
