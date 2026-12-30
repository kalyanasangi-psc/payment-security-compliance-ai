package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Support;
import com.psc.core.evidence.internal.persistence.ReadingStore;
import com.psc.core.transition.EvidenceFacts;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link EvidenceFacts} from accepted evidence mapped to the requirement on the assessment version
 * (tenant-scoped by RLS). Uploads are {@code T2_manual_upload}, neither declarations nor AI output.
 * Facts, dates and procedure types are the answers people recorded; without any the fact namespace
 * is {@code {}}, so sufficiency rules and G3 fail closed.
 */
@Component
class EvidenceFactsService implements EvidenceFacts {

  private final EvidenceStore store;
  private final ReadingStore readings;
  private final JsonMapper json;

  EvidenceFactsService(EvidenceStore store, ReadingStore readings, JsonMapper json) {
    this.store = store;
    this.readings = readings;
    this.json = json;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Shown> shown(UUID versionId, String requirementId) {
    List<ReadingStore.Reading> counting =
        readings.readings(versionId, requirementId).stream()
            .filter(ReadingStore.Reading::counts)
            .toList();
    List<Shown> shown = new ArrayList<>();
    for (ReadingStore.Item item : readings.evidence(versionId, requirementId)) {
      List<String> answers = new ArrayList<>();
      Set<LocalDate> from = new TreeSet<>();
      boolean differs = false;
      boolean unread = false;
      for (ReadingStore.Reading r : counting) {
        if (!r.evidenceVersionId().equals(item.evidenceVersionId())) {
          continue;
        }
        JsonNode given = json.readTree(r.answersJson());
        given.properties().forEach(a -> answers.add(a.getKey() + " = " + a.getValue()));
        from.add(r.evidenceDate());
        JsonNode read =
            json.readTree(r.collectedAnswersJson() == null ? "{}" : r.collectedAnswersJson());
        differs |=
            read.properties().stream().anyMatch(c -> !c.getValue().equals(given.path(c.getKey())));
        unread |=
            item.provider() != null
                && given.properties().stream().anyMatch(a -> !read.has(a.getKey()));
      }
      shown.add(
          new Shown(
              item.fileName(),
              item.versionNo(),
              item.trustLevel(),
              item.createdAt().atZoneSameInstant(ZoneOffset.UTC).toLocalDate(),
              answers,
              List.copyOf(from),
              differs,
              unread));
    }
    return shown;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<EvidenceBasis> basis(UUID versionId, String requirementId) {
    List<Support> support = store.support(versionId, requirementId);
    if (support.isEmpty()) {
      return Optional.empty();
    }
    Set<UUID> evidenceIds = new HashSet<>();
    Set<UUID> contributors = new HashSet<>();
    String maxTrust = null;
    for (Support s : support) {
      // Contributors of every mapped version stay conflicted (SoD, G15).
      if (s.collectedBy() != null) {
        contributors.add(s.collectedBy());
      }
      contributors.addAll(s.connectedBy());
      // Whoever let a linked assessment's evidence count here judged it already.
      contributors.addAll(s.acceptedBy());
      if (!s.current()) {
        continue;
      }
      evidenceIds.add(s.evidenceId());
      if (maxTrust == null || TrustLevels.rank(s.trustLevel()) > TrustLevels.rank(maxTrust)) {
        maxTrust = s.trustLevel();
      }
    }
    ObjectNode facts = json.createObjectNode();
    Set<String> procedures = new HashSet<>();
    List<Reading> counting = new ArrayList<>();
    for (ReadingStore.Reading r : readings.readings(versionId, requirementId)) {
      // Whoever recorded an answer stays conflicted, also after a later one took its place.
      contributors.add(r.recordedBy());
      if (!r.counts()) {
        continue;
      }
      JsonNode answers = json.readTree(r.answersJson());
      answers
          .properties()
          .forEach(a -> facts.withObjectProperty(r.factKey()).set(a.getKey(), a.getValue()));
      procedures.addAll(r.procedureTypes());
      counting.add(
          new Reading(
              r.evidenceId(),
              r.trustLevel(),
              Set.copyOf(r.procedureTypes()),
              r.evidenceDate(),
              r.receivedAt(),
              r.factKey(),
              answers));
    }
    // Contributors stay conflicted even when no mapped version is current (re-review item 3);
    // without current evidence the basis cites nothing and carries no trust level.
    return Optional.of(
        new EvidenceBasis(
            facts, maxTrust, procedures, false, false, evidenceIds, contributors, counting));
  }
}
