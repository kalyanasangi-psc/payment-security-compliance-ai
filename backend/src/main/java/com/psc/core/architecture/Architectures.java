package com.psc.core.architecture;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Confirmed architecture versions, for the modules that build on them. Tenant-scoped (RLS), in the
 * caller's transaction; callers check who may see the environment.
 */
public interface Architectures {

  /** A version that a person confirmed. */
  record Confirmed(UUID architectureVersionId, int versionNo) {}

  /**
   * A component of a version.
   *
   * @param dataTypes kinds of data of the flows that lead through it
   * @param connectedTo components it has a connection with or exchanges data with, by name
   */
  record Component(String name, String type, List<String> dataTypes, List<String> connectedTo) {

    public Component {
      dataTypes = List.copyOf(dataTypes);
      connectedTo = List.copyOf(connectedTo);
    }
  }

  /**
   * What differs between two versions: the components concerned, by the names they have in either,
   * and the kinds of those components.
   */
  record Difference(List<String> components, List<String> types) {

    public Difference {
      components = List.copyOf(components);
      types = List.copyOf(types);
    }
  }

  /** The newest confirmed version of an environment. */
  Optional<Confirmed> latestConfirmed(UUID environmentId);

  Optional<Confirmed> confirmed(UUID architectureVersionId);

  /** By name. */
  List<Component> components(UUID architectureVersionId);

  Difference difference(UUID before, UUID after);

  /** All kinds of components an architecture can have. */
  Set<String> componentTypes();

  /**
   * Who answers for what a version says of a component: whoever recorded it, its connections, flows
   * and boundaries, and whoever saved or confirmed the version.
   *
   * @param since also who saved or confirmed a version after this one, for what was taken out; null
   *     for none
   */
  Set<UUID> authors(UUID architectureVersionId, UUID since, String component);
}
