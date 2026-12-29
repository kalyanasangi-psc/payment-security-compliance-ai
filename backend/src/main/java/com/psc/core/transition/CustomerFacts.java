package com.psc.core.transition;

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

  /** The {@code component} facts of one component by name. */
  ObjectNode component(UUID versionId, String component);

  /** Who declared the facts in force; they do not approve what rests on them (G15). */
  Set<UUID> environmentDeclarants(UUID versionId);

  Set<UUID> componentDeclarants(UUID versionId, String component);
}
