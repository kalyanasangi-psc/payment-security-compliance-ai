package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the pinned rules say about a requirement right now, on the same answers a decision would use
 * (age, trust and contradictions included). Records and changes nothing.
 */
public interface RulePreviews {

  /**
   * One rule's result.
   *
   * @param result the rule's outcome; {@code not_evaluable} when the answers cannot support one
   * @param reason why the answers cannot support an outcome, or null
   */
  record Preview(
      String ruleId, String ruleVersion, String ruleType, String result, String reason) {}

  /**
   * What the pack's scope rules say of each component from what people confirmed about it: {@code
   * in_scope} when a rule says so; {@code investigate} when every rule leaves room for an
   * exclusion; otherwise {@code undetermined}, also for a pack without scope rules. In the order of
   * {@code components}.
   */
  Map<String, String> scopeOf(VersionContext version, Collection<String> components);

  /**
   * Requirements that are not applicable on a proposal of the AI, although the rules no longer say
   * so of the facts confirmed by now.
   */
  List<String> withoutBasis(VersionContext version);

  /** The requirement's rules of these types, or all of them when {@code types} is empty. */
  List<Preview> preview(VersionContext version, String requirementId, Set<String> types);
}
