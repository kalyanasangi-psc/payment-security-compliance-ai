package com.psc.core.assessment.internal;

import com.psc.core.packregistry.PackCatalogue.ScopeCategory;
import java.util.List;
import java.util.function.Predicate;

/**
 * The category of a new scope decision, from what the pinned pack declares (ADR-0033 amendment 6).
 * Either a category (or none), or the code of a refusal; nothing is ever guessed. A category says
 * what a component is. It is no reason for a decision and replaces none of its checks.
 */
record ScopeCategoryChoice(String category, String refusal) {

  static final String UNKNOWN = "SCOPE_CATEGORY_UNKNOWN";
  static final String DECISION = "SCOPE_CATEGORY_DECISION";
  static final String REQUIRED = "SCOPE_CATEGORY_REQUIRED";
  static final String NO_DEFAULT = "SCOPE_CATEGORY_NO_DEFAULT";

  /** What a person chose; null only where the pack has no category for the decision. */
  static ScopeCategoryChoice ofPerson(
      List<ScopeCategory> declared, String chosen, String decision) {
    if (chosen == null) {
      return declared.stream().anyMatch(c -> c.decision().equals(decision))
          ? refused(REQUIRED)
          : new ScopeCategoryChoice(null, null);
    }
    return declared.stream()
        .filter(c -> c.categoryId().equals(chosen))
        .findFirst()
        .map(c ->
            c.decision().equals(decision)
                ? new ScopeCategoryChoice(chosen, null)
                : refused(DECISION))
        .orElseGet(() -> refused(UNKNOWN));
  }

  /**
   * For a proposal of the AI: the pack's default, else the only category that the pack itself ties
   * to the decision, else a refusal, so that a person decides. None only if the pack has none.
   */
  static ScopeCategoryChoice ofAi(List<ScopeCategory> declared, String decision) {
    if (declared.isEmpty()) {
      return new ScopeCategoryChoice(null, null);
    }
    List<String> defaults = ids(declared, decision, ScopeCategory::byDefault);
    List<String> found =
        defaults.isEmpty() ? ids(declared, decision, ScopeCategory::exact) : defaults;
    return found.size() == 1
        ? new ScopeCategoryChoice(found.getFirst(), null)
        : refused(NO_DEFAULT);
  }

  private static List<String> ids(
      List<ScopeCategory> declared, String decision, Predicate<ScopeCategory> which) {
    return declared.stream()
        .filter(c -> c.decision().equals(decision))
        .filter(which)
        .map(ScopeCategory::categoryId)
        .toList();
  }

  private static ScopeCategoryChoice refused(String code) {
    return new ScopeCategoryChoice(null, code);
  }

  String message() {
    return switch (refusal) {
      case UNKNOWN -> "The assessment's compliance pack has no such category";
      case DECISION -> "The category does not go with this decision";
      case REQUIRED -> "The compliance pack has categories for this decision; choose one";
      case NO_DEFAULT ->
          "The compliance pack does not say which category a proposal gets; a person decides";
      default -> throw new IllegalStateException(refusal);
    };
  }
}
