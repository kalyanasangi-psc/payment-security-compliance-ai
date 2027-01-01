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
import java.util.function.Predicate;
import java.util.stream.Stream;

/** A model with the parts of a proposal that are neither known nor proposed before. */
final class ModelAdditions {

  private final UUID runId;

  /** Ids of the components that are there or are added, by name in small letters. */
  private final Map<String, String> byName = new HashMap<>();

  /** What is there or was proposed before, in words, because ids mean nothing across versions. */
  private final Set<List<String>> known = new HashSet<>();

  private final Set<String> ids = new HashSet<>();

  private final Predicate<String> allowed;

  private ModelAdditions(UUID runId, Predicate<String> allowed) {
    this.runId = runId;
    this.allowed = allowed;
  }

  /** Leaves out what does not fit by itself, so that one bad part does not take the others away. */
  static Model to(
      Model before,
      Proposal proposal,
      List<Model> proposedBefore,
      UUID runId,
      Predicate<String> allowed) {
    ModelAdditions additions = new ModelAdditions(runId, allowed);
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
      if (elements.size() < ModelChecks.MAX_ELEMENTS
          && ModelChecks.fits(c.name(), c.version())
          && allowed.test(c.name())
          && (c.version() == null || allowed.test(c.version()))
          && known.add(element(c.name()))) {
        String id = nextId("c");
        byName.put(lower(c.name()), id);
        elements.add(new Element(id, c.type(), c.name(), c.version(), facts(c.readIn())));
      }
    }
    List<Relationship> relationships = new ArrayList<>(before.relationships());
    for (Connection c : p.connections()) {
      String from = byName.get(lower(c.from()));
      String to = byName.get(lower(c.to()));
      if (relationships.size() < ModelChecks.MAX_RELATIONSHIPS
          && from != null
          && to != null
          && !from.equals(to)
          && known.add(connection(c))) {
        relationships.add(new Relationship(nextId("r"), from, to, c.type(), facts(c.readIn())));
      }
    }
    List<DataFlow> flows = new ArrayList<>(before.dataFlows());
    for (Flow f : p.flows()) {
      List<String> path = f.path().stream().map(n -> byName.get(lower(n))).toList();
      if (flows.size() < ModelChecks.MAX_FLOWS
          && ModelChecks.leads(path)
          && known.add(flow(f.kind(), f.dataTypes(), f.path().stream()))) {
        flows.add(
            new DataFlow(
                nextId("f"),
                f.kind(),
                // In the order in which a person's editor sends them, so that it stays the same
                // part.
                f.dataTypes().stream().distinct().sorted().toList(),
                path,
                facts(f.readIn())));
      }
    }
    List<TrustBoundary> boundaries = new ArrayList<>(before.trustBoundaries());
    for (Boundary b : p.boundaries()) {
      List<String> members =
          b.members().stream().map(n -> byName.get(lower(n))).distinct().toList();
      if (boundaries.size() < ModelChecks.MAX_BOUNDARIES
          && ModelChecks.fits(b.name(), null)
          && allowed.test(b.name())
          && members.stream().allMatch(Objects::nonNull)
          && known.add(boundary(b.name()))) {
        boundaries.add(
            new TrustBoundary(
                nextId("b"), b.name(), members.stream().sorted().toList(), facts(b.readIn())));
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
    // The lowest free one: the highest may be as high as an id can be.
    int n = 1;
    while (!ids.add(prefix + "-" + n)) {
      n++;
    }
    return prefix + "-" + n;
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
