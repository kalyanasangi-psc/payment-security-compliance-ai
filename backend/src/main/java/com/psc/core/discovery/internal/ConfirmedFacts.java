package com.psc.core.discovery.internal;

import com.psc.core.discovery.internal.FactStates.Known;
import com.psc.core.discovery.internal.persistence.DiscoveryStore;
import com.psc.core.discovery.internal.persistence.DiscoveryStore.FactRow;
import com.psc.core.transition.CustomerFacts;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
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
  public ObjectNode component(UUID versionId, String component) {
    return confirmed(store.facts(versionId), Objects.requireNonNull(component));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> environmentDeclarants(UUID versionId) {
    return declarants(store.facts(versionId), null);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> componentDeclarants(UUID versionId, String component) {
    return declarants(store.facts(versionId), Objects.requireNonNull(component));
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

  private static Set<UUID> declarants(List<FactRow> all, String component) {
    Set<UUID> people = new HashSet<>();
    for (String fact : names(all, component)) {
      FactStates.lastOfPerson(rows(all, fact, component))
          .ifPresent(r -> people.add(r.recordedBy()));
    }
    return people;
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
