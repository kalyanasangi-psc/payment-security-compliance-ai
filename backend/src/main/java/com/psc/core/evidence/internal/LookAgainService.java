package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.LookAgainStore;
import com.psc.core.evidence.internal.persistence.LookAgainStore.Answered;
import com.psc.core.evidence.internal.persistence.LookAgainStore.Collected;
import com.psc.core.evidence.internal.persistence.LookAgainStore.Found;
import com.psc.core.evidence.internal.persistence.LookAgainStore.Lost;
import com.psc.core.evidence.internal.persistence.ReadingStore;
import com.psc.core.evidence.internal.persistence.ReadingStore.YesNo;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.packregistry.PackCatalogue.PackVersion;
import com.psc.core.packregistry.PackCatalogue.Pinned;
import com.psc.core.packregistry.PackCatalogue.Rule;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.pack.semver.Semver;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What needs another look, and why (FR-CONT-01 to 04, ADR-0035). It never changes a result: a
 * person looks, answers the questions again or starts a new version of the assessment.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LookAgainService {

  static final String EXPIRED = "evidence_expired";
  static final String VALUE = "value_changed";
  static final String STANDARD = "standard_changed";
  static final String SHARED = "shared_evidence_changed";
  static final String DIFFER = "answers_differ";

  /** {@code detail}: the title of what the pack asks for, or the new version of the standard. */
  record Hint(
      String cause, UUID subjectId, List<String> requirementIds, String detail, String since) {

    Hint {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  private record Change(UUID from, UUID to) {}

  private final LookAgainStore store;
  private final EvidenceReadingService readings;
  private final ReadingStore answers;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final CoreTransitions transitions;
  private final Outbox outbox;
  private final JsonMapper json;
  private final Clock clock;

  /** Pack versions never change, so what differs between two of them does not either. */
  private final Map<Change, List<String>> changes = new ConcurrentHashMap<>();

  LookAgainService(
      LookAgainStore store,
      EvidenceReadingService readings,
      ReadingStore answers,
      VersionLookup versions,
      PackCatalogue catalogue,
      CoreTransitions transitions,
      Outbox outbox,
      JsonMapper json,
      Clock clock) {
    this.store = store;
    this.readings = readings;
    this.answers = answers;
    this.versions = versions;
    this.catalogue = catalogue;
    this.transitions = transitions;
    this.outbox = outbox;
    this.json = json;
    this.clock = clock;
  }

  List<Hint> list(UUID assessmentId) {
    return hints(EvidenceService.visible(versions.current(assessmentId).orElse(null)));
  }

  /** Looks an assessment through and announces what was not known before. */
  void look(UUID assessmentId) {
    VersionContext version = versions.current(assessmentId).orElse(null);
    if (version == null || "cancelled".equals(version.lifecycleState())) {
      return;
    }
    boolean added = false;
    for (Hint h : hints(version)) {
      if (h.cause().equals(VALUE)) {
        continue; // read from what was found before
      }
      added |= add(version, h.cause(), h.subjectId(), "", h.requirementIds());
    }
    Set<List<Object>> known = new HashSet<>();
    store.found(version.versionId()).stream()
        .filter(f -> f.cause().equals(VALUE))
        .forEach(f -> known.add(List.of(f.subjectId(), f.definitionId())));
    for (Collected c : store.collectedAnew(version.versionId())) {
      if (!known.contains(List.<Object>of(c.evidenceVersionId(), c.definitionId()))
          && differs(c, version)) {
        added |= add(version, VALUE, c.evidenceVersionId(), c.definitionId(), c.requirementIds());
      }
    }
    if (added) {
      outbox.append(
          "assessment.look_again",
          "assessment",
          assessmentId.toString(),
          List.of(version.versionId().toString()));
    }
  }

  /** The assessments an accepted file may matter to: its own, and those that accepted it. */
  List<UUID> concerned(UUID evidenceId) {
    return store.acceptedIn(evidenceId);
  }

  private boolean add(
      VersionContext v,
      String cause,
      UUID subject,
      String definitionId,
      List<String> requirementIds) {
    return store.insert(
        v.assessmentId(), v.versionId(), cause, subject, definitionId, requirementIds);
  }

  /** What is so at this moment. A changed value is found when it arrives and is read back here. */
  private List<Hint> hints(VersionContext version) {
    Optional<Pinned> pinned =
        catalogue.pinned(version.packVersionId()).filter(p -> !p.integrityFailed());
    if ("cancelled".equals(version.lifecycleState()) || pinned.isEmpty()) {
      return List.of();
    }
    Map<String, EvidenceDefinition> definitions =
        catalogue.evidenceDefinitions(version.packVersionId()).stream()
            .collect(
                Collectors.toMap(
                    EvidenceDefinition::definitionId, Function.identity(), (a, b) -> a));
    List<Found> before = store.found(version.versionId());
    Map<String, LocalDate> since = new HashMap<>();
    before.forEach(f -> since.put(f.cause() + f.subjectId(), f.since()));
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    List<Hint> found = new ArrayList<>();
    expired(store.answered(version.versionId()), definitions, version, today).forEach(found::add);
    List<Found> values = before.stream().filter(f -> f.cause().equals(VALUE)).toList();
    if (!values.isEmpty()) {
      List<Collected> waiting = store.collectedAnew(version.versionId());
      for (Found f : values) {
        waiting.stream()
            .filter(c ->
                c.evidenceVersionId().equals(f.subjectId())
                    && c.definitionId().equals(f.definitionId()))
            .map(c ->
                new Hint(
                    VALUE,
                    f.subjectId(),
                    c.requirementIds(),
                    title(definitions, c.definitionId()),
                    f.since().toString()))
            .forEach(found::add);
      }
    }
    for (Lost lost : store.lost(version.versionId())) {
      List<String> open = expecting(version, lost.requirementIds());
      if (!open.isEmpty()) {
        found.add(
            new Hint(SHARED, lost.shareId(), open, title(definitions, lost.definitionId()), null));
      }
    }
    found.addAll(differing(version, definitions));
    standard(pinned.get().version()).ifPresent(found::add);
    return found.stream()
        .map(h ->
            new Hint(
                h.cause(),
                h.subjectId(),
                h.requirementIds(),
                h.detail(),
                h.since() != null
                    ? h.since()
                    : since.getOrDefault(h.cause() + h.subjectId(), today).toString()))
        .sorted(Comparator.comparing(Hint::since).reversed().thenComparing(Hint::cause))
        .toList();
  }

  /**
   * The same question answered with yes for one file and with no for another, whatever requirements
   * they serve (FR-VAL-04). Either one is wrong or they are about different things: a person looks.
   */
  private List<Hint> differing(
      VersionContext version, Map<String, EvidenceDefinition> definitions) {
    Map<String, List<YesNo>> questions = new LinkedHashMap<>();
    for (YesNo a : answers.yesOrNo(version.versionId())) {
      questions.computeIfAbsent(a.factKey() + "." + a.question(), k -> new ArrayList<>()).add(a);
    }
    Map<UUID, Hint> found = new LinkedHashMap<>();
    for (List<YesNo> same : questions.values()) {
      if (same.stream().map(YesNo::yes).distinct().count() < 2) {
        continue;
      }
      List<String> concerned =
          expecting(
              version,
              same.stream()
                  .flatMap(a -> a.requirementIds().stream())
                  .collect(Collectors.toCollection(TreeSet::new)));
      YesNo latest = same.getLast();
      if (!concerned.isEmpty()) {
        found.merge(
            latest.readingId(),
            new Hint(DIFFER, latest.readingId(), concerned, asked(definitions, latest), null),
            LookAgainService::together);
      }
    }
    return List.copyOf(found.values());
  }

  private static Hint together(Hint a, Hint b) {
    Set<String> ids = new TreeSet<>(a.requirementIds());
    ids.addAll(b.requirementIds());
    String detail =
        Stream.of(a.detail(), b.detail())
            .filter(Objects::nonNull)
            .distinct()
            .collect(Collectors.joining("; "));
    return new Hint(
        a.cause(), a.subjectId(), List.copyOf(ids), detail.isEmpty() ? null : detail, null);
  }

  /** The question in the words of the pack. */
  private static String asked(Map<String, EvidenceDefinition> definitions, YesNo answer) {
    EvidenceDefinition d = definitions.get(answer.definitionId());
    return d == null
        ? null
        : d.questions().stream()
            .filter(q -> q.fact().equals(answer.question()))
            .map(PackCatalogue.Question::text)
            .findFirst()
            .orElse(d.title());
  }

  /** The newest answers of a definition for a requirement are older than the standard allows. */
  private List<Hint> expired(
      List<Answered> answered,
      Map<String, EvidenceDefinition> definitions,
      VersionContext version,
      LocalDate today) {
    Map<String, Answered> newest = new HashMap<>();
    for (Answered a : answered) {
      for (String requirementId : a.requirementIds()) {
        newest.merge(
            a.definitionId() + " " + requirementId,
            a,
            (x, y) -> y.evidenceDate().isAfter(x.evidenceDate()) ? y : x);
      }
    }
    Map<Answered, Set<String>> old = new HashMap<>();
    newest.forEach((key, a) -> {
      EvidenceDefinition d = definitions.get(a.definitionId());
      if (d != null && a.evidenceDate().isBefore(today.minusDays(d.validityDays()))) {
        old.computeIfAbsent(a, k -> new TreeSet<>()).add(key.substring(key.indexOf(' ') + 1));
      }
    });
    List<Hint> found = new ArrayList<>();
    old.forEach((a, requirementIds) -> {
      List<String> still = expecting(version, requirementIds);
      if (!still.isEmpty()) {
        found.add(
            new Hint(EXPIRED, a.readingId(), still, title(definitions, a.definitionId()), null));
      }
    });
    return found;
  }

  private List<String> expecting(VersionContext version, java.util.Collection<String> ids) {
    return ids.stream()
        .filter(r -> transitions.expectsEvidence(version.versionId(), r))
        .sorted()
        .toList();
  }

  private static String title(Map<String, EvidenceDefinition> definitions, String id) {
    return definitions.containsKey(id) ? definitions.get(id).title() : null;
  }

  /** Whether the product now reads something else than what was recorded before. */
  private boolean differs(Collected c, VersionContext version) {
    Map<String, JsonNode> now = readings.collectedNow(c.evidenceId(), version, c.definitionId());
    JsonNode before = json.readTree(c.answersJson());
    return now.entrySet().stream()
        .anyMatch(e -> before.has(e.getKey()) && !before.path(e.getKey()).equals(e.getValue()));
  }

  private Optional<Hint> standard(PackVersion mine) {
    return catalogue
        .publishedOrBroken(mine.packId())
        // A broken version is nothing to move to, and must not hide the other causes.
        .filter(p -> !p.integrityFailed())
        .map(Pinned::version)
        .filter(p ->
            !p.defective()
                && Semver.parse(p.packVersion()).compareTo(Semver.parse(mine.packVersion())) > 0)
        .map(p ->
            new Hint(
                STANDARD,
                p.versionId(),
                changes.computeIfAbsent(new Change(mine.versionId(), p.versionId()), this::changed),
                p.packVersion(),
                null));
  }

  /** Requirements that are new, gone, or asked about, judged or tested differently. */
  private List<String> changed(Change change) {
    Map<String, Object> before = shape(change.from());
    Map<String, Object> after = shape(change.to());
    Set<String> ids = new TreeSet<>(before.keySet());
    ids.addAll(after.keySet());
    List<String> differ =
        ids.stream().filter(id -> !Objects.equals(before.get(id), after.get(id))).toList();
    return differ.isEmpty() ? List.copyOf(ids) : differ;
  }

  private Map<String, Object> shape(UUID packVersionId) {
    List<EvidenceDefinition> definitions = catalogue.evidenceDefinitions(packVersionId);
    Map<String, Object> shape = new HashMap<>();
    for (String id : catalogue.reportBasis(packVersionId).requirements().keySet()) {
      shape.put(
          id,
          List.of(
              catalogue.requirement(packVersionId, id),
              catalogue.permittedText(packVersionId, id),
              definitions.stream().filter(d -> d.requirementIds().contains(id)).toList(),
              catalogue.rules(packVersionId, id).stream().map(Rule::definition).toList()));
    }
    return shape;
  }

  /** Whether there is something to look at now. */
  boolean any(UUID assessmentId) {
    return versions.current(assessmentId).map(v -> !hints(v).isEmpty()).orElse(false);
  }
}
