package com.psc.core.commoncontrols.internal;

import com.psc.core.commoncontrols.CommonControls;
import com.psc.core.commoncontrols.internal.persistence.ControlStore;
import com.psc.core.commoncontrols.internal.persistence.ControlStore.Mapping;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.packregistry.PackCatalogue.PackVersion;
import com.psc.core.packregistry.PackCatalogue.Pinned;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.pack.semver.Semver;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Finds what two standards have in common through the approved control library. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ControlMatcher implements CommonControls {

  private final ControlStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;

  ControlMatcher(ControlStore store, VersionLookup versions, PackCatalogue catalogue) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
  }

  @Override
  public List<Match> matches(VersionContext version, List<String> requirementIds, String provider) {
    List<UUID> linked = store.linked(version.assessmentId());
    if (linked.isEmpty()) {
      return List.of();
    }
    List<Mapping> library = store.mappings();
    Optional<PackVersion> mine = usable(version);
    if (library.isEmpty() || mine.isEmpty()) {
      return List.of();
    }
    Set<String> controls = new LinkedHashSet<>();
    library.stream()
        .filter(m -> applies(m, mine.get()) && requirementIds.contains(m.requirementId()))
        .forEach(m -> controls.add(m.controlId()));
    List<Match> found = new ArrayList<>();
    for (UUID id : linked) {
      versions
          .current(id)
          .filter(other -> !other.immutable())
          .ifPresent(other -> found.addAll(in(other, library, controls, provider)));
    }
    return found;
  }

  private List<Match> in(
      VersionContext other, List<Mapping> library, Set<String> controls, String provider) {
    Optional<PackVersion> pack = usable(other);
    if (pack.isEmpty() || controls.isEmpty()) {
      return List.of();
    }
    List<Mapping> common =
        library.stream()
            .filter(m -> controls.contains(m.controlId()) && applies(m, pack.get()))
            .toList();
    String name = store.place(other.assessmentId()).orElseThrow().name();
    List<Match> found = new ArrayList<>();
    for (EvidenceDefinition d : catalogue.evidenceDefinitions(other.packVersionId())) {
      if (!d.accepts(provider)) {
        continue;
      }
      List<Mapping> here =
          common.stream().filter(m -> d.requirementIds().contains(m.requirementId())).toList();
      if (!here.isEmpty()) {
        found.add(
            new Match(
                other,
                name,
                pack.get().packId(),
                d.definitionId(),
                d.title(),
                here.stream()
                    .map(m -> new Common(m.requirementId(), m.controlId(), m.title()))
                    .toList()));
      }
    }
    return found;
  }

  /** The pack version, unless it fails its integrity check: then nothing is suggested. */
  private Optional<PackVersion> usable(VersionContext version) {
    return catalogue
        .pinned(version.packVersionId())
        .filter(p -> !p.integrityFailed())
        .map(Pinned::version);
  }

  private static boolean applies(Mapping m, PackVersion pack) {
    return m.packId().equals(pack.packId())
        && Semver.satisfies(pack.packVersion(), m.packVersions());
  }

  @Override
  public List<UUID> linked(UUID assessmentId) {
    return store.linked(assessmentId);
  }

  @Override
  public List<String> titles(List<String> controlIds) {
    return store.mappings().stream()
        .filter(m -> controlIds.contains(m.controlId()))
        .map(Mapping::title)
        .distinct()
        .toList();
  }

  @Override
  public Optional<Boolean> sample() {
    return store.sample();
  }
}
