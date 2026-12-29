package com.psc.core.transition;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.node.ObjectNode;

/**
 * Port: what people confirmed about the customer's environment, implemented by the discovery
 * module. What is missing, unknown, contradictory or only inferred by the AI is not in it, so rules
 * that need it stay without a result.
 */
public interface CustomerFacts {

  /** The {@code environment} facts of a version by name. */
  ObjectNode environment(UUID versionId);

  /**
   * The {@code component} facts by name of the component, whatever its capitals. A name nobody
   * recorded a fact about is not in it.
   */
  Map<String, ObjectNode> components(UUID versionId);

  /**
   * Everybody who ever recorded one of these facts, also if somebody else recorded it again later;
   * they do not approve what rests on them (G15).
   */
  Set<UUID> environmentDeclarants(UUID versionId);

  Set<UUID> componentDeclarants(UUID versionId, String component);
}
