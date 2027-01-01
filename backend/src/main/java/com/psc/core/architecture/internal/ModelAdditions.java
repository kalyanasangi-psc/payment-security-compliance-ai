package com.psc.core.architecture.internal;

import com.psc.core.architecture.ArchitectureProposals.Boundary;
import com.psc.core.architecture.ArchitectureProposals.Component;
import com.psc.core.architecture.ArchitectureProposals.Connection;
import com.psc.core.architecture.ArchitectureProposals.Flow;
import com.psc.core.architecture.ArchitectureProposals.Proposal;
import com.psc.core.architecture.ArchitectureProposals.ReadIn;
import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Fact;
import com.psc.core.architecture.internal.Model.Part;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.Source;
import com.psc.core.architecture.internal.Model.TrustBoundary;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** A model with the parts of a proposal that are neither known nor proposed before. */
final class ModelAdditions {

  private final UUID runId;

  /** Ids of the components that are there or are added, by name in small letters. */
  private final Map<String, String> byName = new HashMap<>();

  /** What is there or was proposed before, in words, because ids mean nothing across versions. */
  private final Set<List<String>> known = new HashSet<>();

  private final Set<String> ids = new HashSet<>();

  private ModelAdditions(UUID runId) {
    this.runId = runId;
  }

  static Model to(Model before, Proposal proposal, List<Model> proposedBefore, UUID runId) {
    ModelAdditions additions = new ModelAdditions(runId);
    for (Model model : proposedBefore) {
      additions.remember(model);
    }
    additions.remember(before);
    before.elements().forEach(e -> additions.byName.put(lower(e.name()), e.elementId()));
    return additions.add(before, proposal);
  }

  private Model add(Model before, Proposal p) {
    List<Element> elements = new ArrayList<>(before.elements());
    for (Component c : p.components()) {
      if (known.add(element(c.name()))) {
        String id = nextId("c");
        byName.put(lower(c.name()), id);
        elements.add(new Element(id, c.type(), c.name(), c.version(), facts(c.readIn())));
      }
    }
    List<Relationship> relationships = new ArrayList<>(before.relationships());
    for (Connection c : p.connections()) {
      String from = byName.get(lower(c.from()));
      String to = byName.get(lower(c.to()));
      if (from != null && to != null && !from.equals(to) && known.add(connection(c))) {
        relationships.add(new Relationship(nextId("r"), from, to, c.type(), facts(c.readIn())));
      }
    }
    List<DataFlow> flows = new ArrayList<>(before.dataFlows());
    for (Flow f : p.flows()) {
      List<String> path = f.path().stream().map(n -> byName.get(lower(n))).toList();
      if (path.stream().allMatch(Objects::nonNull)
          && known.add(flow(f.kind(), f.dataTypes(), f.path().stream()))) {
        flows.add(
            new DataFlow(
                nextId("f"),
                f.kind(),
                f.dataTypes().stream().distinct().toList(),
                path,
                facts(f.readIn())));
      }
    }
    List<TrustBoundary> boundaries = new ArrayList<>(before.trustBoundaries());
    for (Boundary b : p.boundaries()) {
      List<String> members =
          b.members().stream().map(n -> byName.get(lower(n))).distinct().toList();
      if (members.stream().allMatch(Objects::nonNull) && known.add(boundary(b.name()))) {
        boundaries.add(new TrustBoundary(nextId("b"), b.name(), members, facts(b.readIn())));
      }
    }
    return new Model(elements, relationships, flows, boundaries);
  }

  private void remember(Model model) {
    Map<String, String> names = new HashMap<>();
    model.elements().forEach(e -> names.put(e.elementId(), e.name()));
    model.elements().forEach(e -> known.add(element(e.name())));
    model
        .relationships()
        .forEach(r ->
            known.add(
                connection(
                    new Connection(names.get(r.from()), names.get(r.to()), r.type(), null))));
    model
        .dataFlows()
        .forEach(f -> known.add(flow(f.kind(), f.dataTypes(), f.path().stream().map(names::get))));
    model.trustBoundaries().forEach(b -> known.add(boundary(b.name())));
    Stream.of(model.elements(), model.relationships(), model.dataFlows(), model.trustBoundaries())
        .flatMap(List::stream)
        .map(Part::id)
        .forEach(ids::add);
  }

  private static List<String> element(String name) {
    return List.of("element", lower(name));
  }

  private static List<String> connection(Connection c) {
    return List.of("relationship", lower(c.from()), lower(c.to()), c.type());
  }

  private static List<String> flow(String kind, List<String> dataTypes, Stream<String> path) {
    return List.of(
        "flow",
        kind,
        String.join(",", dataTypes.stream().distinct().sorted().toList()),
        String.join("|", path.map(ModelAdditions::lower).toList()));
  }

  private static List<String> boundary(String name) {
    return List.of("boundary", lower(name));
  }

  private String nextId(String prefix) {
    int highest =
        ids.stream()
            .filter(id -> id.startsWith(prefix + "-"))
            .mapToInt(id -> Integer.parseInt(id.substring(prefix.length() + 1)))
            .max()
            .orElse(0);
    String id = prefix + "-" + (highest + 1);
    ids.add(id);
    return id;
  }

  private List<Fact> facts(ReadIn readIn) {
    return Fact.inferred(
        runId,
        new Source(
            readIn.evidence() ? "evidence_record" : "chat_message", readIn.ref().toString()));
  }

  private static String lower(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
