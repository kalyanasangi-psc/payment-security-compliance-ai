package com.psc.core.architecture.internal;

import com.psc.core.architecture.Architectures;
import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.persistence.ArchitectureStore;
import com.psc.core.architecture.internal.persistence.ArchitectureStore.VersionRow;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link Architectures} from the stored versions. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ConfirmedArchitectures implements Architectures {

  private final ArchitectureStore store;

  ConfirmedArchitectures(ArchitectureStore store) {
    this.store = store;
  }

  @Override
  public Optional<Confirmed> latestConfirmed(UUID environmentId) {
    return store.latestConfirmed(environmentId).map(ConfirmedArchitectures::confirmed);
  }

  @Override
  public Optional<Confirmed> confirmed(UUID architectureVersionId) {
    return store
        .version(architectureVersionId)
        .filter(v -> "confirm".equals(v.decision()))
        .map(ConfirmedArchitectures::confirmed);
  }

  @Override
  public List<Architectures.Component> components(UUID architectureVersionId) {
    return components(store.model(architectureVersionId));
  }

  static List<Architectures.Component> components(Model model) {
    Map<String, String> names = new HashMap<>();
    model.elements().forEach(e -> names.put(e.elementId(), e.name()));
    Map<String, Set<String>> data = new HashMap<>();
    Map<String, Set<String>> connected = new HashMap<>();
    for (Relationship r : model.relationships()) {
      connect(connected, names, r.from(), r.to());
    }
    for (DataFlow f : model.dataFlows()) {
      f.path().forEach(id -> set(data, id).addAll(f.dataTypes()));
      for (int i = 1; i < f.path().size(); i++) {
        connect(connected, names, f.path().get(i - 1), f.path().get(i));
      }
    }
    return model.elements().stream()
        .map(e ->
            new Architectures.Component(
                e.name(),
                e.type(),
                List.copyOf(set(data, e.elementId())),
                List.copyOf(set(connected, e.elementId()))))
        .toList();
  }

  @Override
  public Difference difference(UUID before, UUID after) {
    Model old = store.model(before);
    Model now = store.model(after);
    ModelDiff diff = ModelDiff.of(old, now);
    Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    names.addAll(diff.affectedComponents());
    return new Difference(
        diff.affectedComponents(),
        Stream.concat(old.elements().stream(), now.elements().stream())
            .filter(e -> names.contains(e.name()))
            .map(Element::type)
            .distinct()
            .sorted()
            .toList());
  }

  @Override
  public Set<String> componentTypes() {
    return Model.ELEMENT_TYPES;
  }

  @Override
  public Set<UUID> authors(UUID architectureVersionId, UUID since, String component) {
    Model model = store.model(architectureVersionId);
    Set<UUID> people = new HashSet<>(store.people(architectureVersionId, since));
    Set<String> ids =
        model.elements().stream()
            .filter(e -> e.name().equalsIgnoreCase(component))
            .map(Element::elementId)
            .collect(Collectors.toSet());
    Stream.<Stream<? extends Model.Part>>of(
            model.elements().stream().filter(e -> ids.contains(e.elementId())),
            model.relationships().stream()
                .filter(r -> ids.contains(r.from()) || ids.contains(r.to())),
            model.dataFlows().stream().filter(f -> f.path().stream().anyMatch(ids::contains)),
            model.trustBoundaries().stream()
                .filter(b -> b.members().stream().anyMatch(ids::contains)))
        .flatMap(parts -> parts)
        .flatMap(p -> p.facts().stream())
        .flatMap(f -> f.sources().stream())
        .filter(s -> "customer_confirmation".equals(s.kind()))
        .forEach(s -> people.add(UUID.fromString(s.ref())));
    return people;
  }

  private static void connect(
      Map<String, Set<String>> connected, Map<String, String> names, String one, String other) {
    set(connected, one).add(names.get(other));
    set(connected, other).add(names.get(one));
  }

  private static Set<String> set(Map<String, Set<String>> sets, String id) {
    return sets.computeIfAbsent(id, k -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
  }

  private static Confirmed confirmed(VersionRow v) {
    return new Confirmed(v.id(), v.versionNo());
  }
}
