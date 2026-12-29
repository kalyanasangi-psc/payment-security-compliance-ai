package com.psc.core.discovery.internal;

import com.psc.core.discovery.internal.FactStates.Known;
import com.psc.core.discovery.internal.persistence.DiscoveryStore;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.FactRow;
import com.psc.core.transition.CustomerFacts;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** {@link CustomerFacts}: only what a person confirmed and nothing contradicts. */
@Component
class ConfirmedFacts implements CustomerFacts {

  private final DiscoveryStore store;
  private final JsonMapper json;

  ConfirmedFacts(DiscoveryStore store, JsonMapper json) {
    this.store = store;
    this.json = json;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public ObjectNode environment(UUID versionId) {
    return confirmed(store.facts(versionId), null);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, ObjectNode> components(UUID versionId) {
    List<FactRow> all = store.facts(versionId);
    Map<String, ObjectNode> facts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    all.stream()
        .map(FactRow::component)
        .filter(Objects::nonNull)
        .distinct()
        .forEach(c -> facts.put(c, confirmed(all, c)));
    return facts;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> environmentDeclarants(UUID versionId) {
    return declarants(versionId, Objects::isNull);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> componentDeclarants(UUID versionId, String component) {
    return declarants(versionId, component::equalsIgnoreCase);
  }

  private Set<UUID> declarants(UUID versionId, Predicate<String> component) {
    return store.facts(versionId).stream()
        .filter(r -> r.recordedBy() != null && component.test(r.component()))
        .map(FactRow::recordedBy)
        .collect(Collectors.toSet());
  }

  private ObjectNode confirmed(List<FactRow> all, String component) {
    ObjectNode facts = json.createObjectNode();
    for (String fact : names(all, component)) {
      Known known = FactStates.of(rows(all, fact, component));
      if (known.value() != null) {
        facts.set(fact.substring(fact.indexOf('.') + 1), known.value());
      }
    }
    return facts;
  }

  private static Set<String> names(List<FactRow> all, String component) {
    Set<String> names = new TreeSet<>();
    all.stream()
        .filter(r -> Objects.equals(r.component(), component))
        .forEach(r -> names.add(r.fact()));
    return names;
  }

  static List<FactRow> rows(List<FactRow> all, String fact, String component) {
    return all.stream()
        .filter(r -> r.fact().equals(fact) && Objects.equals(r.component(), component))
        .toList();
  }
}
