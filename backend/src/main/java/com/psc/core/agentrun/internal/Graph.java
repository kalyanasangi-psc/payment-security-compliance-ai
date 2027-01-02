package com.psc.core.agentrun.internal;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Graphs Core may start (ADR-0003 §3) with their permission scopes: the versioned table of
 * INTERNAL_TOOL_CONTRACTS.md §3. A token carries exactly the AI-callable tools whose permission is
 * in its graph's scopes; {@code core-only} and {@code human-or-core-only} never are.
 */
enum Graph {
  DISCOVERY(
      "assessment:read",
      "architecture:read",
      "architecture:propose",
      "evidence:search",
      "evidence:read",
      "catalogue:read",
      "facts:read",
      "chat:read",
      "chat:post"),
  SCOPING_APPLICABILITY(
      "assessment:read",
      "architecture:read",
      "catalogue:read",
      "knowledge:search",
      "evidence:search",
      "rules:evaluate",
      "scope:propose",
      "applicability:propose",
      "facts:read",
      "chat:post"),
  PLANNING_COLLECTION(
      "assessment:read",
      "catalogue:read",
      "evidence:plan",
      "evidence:collect",
      "evidence:draft",
      "testing:read",
      "testing:plan"),
  VALIDATION_GAPS(
      "assessment:read",
      "evidence:read",
      "evidence:search",
      "knowledge:search",
      "rules:evaluate",
      "catalogue:read",
      "testing:read",
      "finding:propose",
      "review:request"),
  VERIFICATION(
      "assessment:read",
      "evidence:read",
      "catalogue:read",
      "rules:evaluate",
      "verification:propose"),
  REPORTING("assessment:read", "report:generate");

  /** Version of this scope table, pinned on every run (INTERNAL_TOOL_CONTRACTS.md §3). */
  static final String SCOPE_TABLE_VERSION = "3";

  /** Scope granted to every graph. */
  static final String ALL = "run:complete";

  /** Permissions that are never placed in a token. */
  static final Set<String> NEVER = Set.of("core-only", "human-or-core-only");

  private final Set<String> scopes;

  Graph(String... scopes) {
    this.scopes = Set.of(scopes);
  }

  /**
   * The version Core starts, pinned on every run; the AI service refuses any other. It changes with
   * the calls a graph makes: scoping 0.4.0 no longer names a scope category (ADR-0033 amendment 6),
   * discovery 0.4.0 also proposes parts of the architecture, and scoping 0.5.0 and validation 0.4.0
   * take a part of a large standard and judge every testing procedure (ADR-0025 amendment 9).
   * Planning 0.1.0 is new with them.
   */
  String version() {
    return switch (this) {
      case SCOPING_APPLICABILITY -> "0.5.0";
      case DISCOVERY, VALIDATION_GAPS -> "0.4.0";
      case PLANNING_COLLECTION -> "0.1.0";
      case REPORTING -> "0.1.0";
      default -> "0.3.0";
    };
  }

  /** API and token name, for example {@code scoping_applicability}. */
  String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  boolean grants(String permission) {
    return !NEVER.contains(permission) && (ALL.equals(permission) || scopes.contains(permission));
  }

  static Optional<Graph> byCode(String code) {
    return Arrays.stream(values()).filter(g -> g.code().equals(code)).findFirst();
  }
}
