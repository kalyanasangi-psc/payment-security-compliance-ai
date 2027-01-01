package com.psc.core.architecture;

import java.util.List;
import java.util.UUID;

/**
 * What a run of the AI read about a customer's systems (FR-ARCH-02, FR-ARCH-04). In the caller's
 * transaction and tenant; the caller has checked that the words stand in the source.
 */
public interface ArchitectureProposals {

  /** The message or the piece of evidence in which something was read. */
  record ReadIn(boolean evidence, UUID ref) {}

  /** A component; {@code version} is null where nobody says it. */
  record Component(String type, String name, String version, ReadIn readIn) {}

  /** A connection between two components, by name. */
  record Connection(String from, String to, String type, ReadIn readIn) {}

  /** The way kinds of data take through components, by name. */
  record Flow(String kind, List<String> dataTypes, List<String> path, ReadIn readIn) {

    public Flow {
      dataTypes = List.copyOf(dataTypes);
      path = List.copyOf(path);
    }
  }

  /** Components inside one trust boundary, by name. */
  record Boundary(String name, List<String> members, ReadIn readIn) {

    public Boundary {
      members = List.copyOf(members);
    }
  }

  /** Parts to add; a part that names an unknown component is left out. */
  record Proposal(
      List<Component> components,
      List<Connection> connections,
      List<Flow> flows,
      List<Boundary> boundaries) {

    public Proposal {
      components = List.copyOf(components);
      connections = List.copyOf(connections);
      flows = List.copyOf(flows);
      boundaries = List.copyOf(boundaries);
    }
  }

  /**
   * Adds the parts that are new to the architecture of the run's environment, as a version that
   * counts for nothing until a person confirms it.
   *
   * @return the id of the version; null when nothing is new, or when a person has to decide about
   *     the newest version first
   */
  UUID propose(UUID runId, Proposal proposal);
}
