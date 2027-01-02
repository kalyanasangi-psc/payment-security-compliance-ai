package com.psc.core.agentrun.internal;

import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The identifiers-only runtime {@code input} of a run (INTERNAL_TOOL_CONTRACTS.md §5).
 *
 * <p>A Validation & Gaps run gets {@code evidenceIds}: comma-separated ids of current, accepted
 * evidence mapped on the run's version to the requirements the graph validates. Phase 1 has no
 * retrieval tool, so this is how the run learns which evidence it may read and cite. The selection
 * mirrors the AI service's own plan: requirements in {@code get_applicable_requirements} order
 * whose applicability is {@code applicable} or {@code conditionally_applicable}, at most {@value
 * #MAX_REQUIREMENTS}; per requirement at most {@value #MAX_PER_REQUIREMENT} items in id order; at
 * most {@value #MAX_TOTAL} distinct items in all. The evidence comes from {@link EvidenceFacts}
 * (tenant-scoped by RLS, same basis as the tool checks); nothing but ids is sent, and the AI
 * service still reads each item through {@code get_evidence}, which Core checks again.
 */
@Component
class RunInput {

  static final String EVIDENCE_IDS = "evidenceIds";

  /** The part of the standard the run is for, comma-separated; absent: all of it. */
  static final String REQUIREMENT_IDS = "requirementIds";

  /**
   * Requirements of the batch whose current evidence did not fit the total cap: comma-separated
   * requirement ids in plan order. The AI service must not propose a status for them; it requests
   * human review (reason evidence_truncated).
   */
  static final String EVIDENCE_TRUNCATED = "evidenceTruncated";

  /**
   * Present when not every cut requirement fits {@link #TRUNCATED_BUDGET}: how many were left out.
   * The AI service then treats every batch requirement after the last one listed as cut too
   * (over-escalating is safe; silence is not).
   */
  static final String EVIDENCE_TRUNCATED_OVERFLOW = "evidenceTruncatedOverflow";

  /**
   * Characters for the {@code evidenceTruncated} list, so that the start request stays well inside
   * the AI service's 16 KiB body limit next to 100 evidence ids (about 3.7 KB) and the token.
   */
  static final int TRUNCATED_BUDGET = 4000;

  /** The AI service's batch limit ({@code MAX_REQUIREMENTS} in graphs/common.py). */
  static final int MAX_REQUIREMENTS = 1000;

  static final int MAX_PER_REQUIREMENT = 5;
  static final int MAX_TOTAL = 100;
  static final int MAX_FOR_DISCOVERY = 10;

  private static final Set<String> VALIDATED = Set.of("applicable", "conditionally_applicable");

  private final RequirementStatuses statuses;
  private final EvidenceFacts evidence;
  private final BiFunction<UUID, Set<UUID>, Set<UUID>> fromElsewhere;

  @Autowired
  RunInput(RequirementStatuses statuses, EvidenceFacts evidence, EvidenceRecords records) {
    this(statuses, evidence, records::fromElsewhere);
  }

  RunInput(
      RequirementStatuses statuses,
      EvidenceFacts evidence,
      BiFunction<UUID, Set<UUID>, Set<UUID>> fromElsewhere) {
    this.statuses = statuses;
    this.evidence = evidence;
    this.fromElsewhere = fromElsewhere;
  }

  /**
   * The evidence of a requirement a run may read, and how much was left out because it belongs to a
   * linked assessment: a run is bound to one assessment (ADR-0035).
   */
  private record Readable(Set<UUID> ids, int leftOut) {}

  private Readable readable(VersionContext version, String requirementId) {
    Set<UUID> all =
        evidence
            .basis(version.versionId(), requirementId)
            .map(EvidenceFacts.EvidenceBasis::evidenceIds)
            .orElse(Set.of());
    Set<UUID> elsewhere = fromElsewhere.apply(version.assessmentId(), all);
    Set<UUID> ids = new HashSet<>(all);
    ids.removeAll(elsewhere);
    return new Readable(ids, elsewhere.size());
  }

  /**
   * The evidence chosen for a run: ids in input order, how many validated requirements were
   * considered, the batch requirements whose current evidence the run was not given (the total
   * cap), in plan order, and whether anything was cut, including validated requirements beyond the
   * graph's batch.
   */
  record Selection(List<UUID> ids, int requirements, List<String> cut, boolean truncated) {

    Selection {
      ids = List.copyOf(ids);
      cut = List.copyOf(cut);
    }
  }

  /** A run's start input and the audit details that describe it (counts, never ids). */
  record Prepared(Map<String, String> input, Map<String, String> audit) {

    Prepared {
      input = Map.copyOf(input);
      audit = Map.copyOf(audit);
    }
  }

  /** The start input of a run of {@code graph}; {@code requirementId} only for verification. */
  @Transactional(propagation = Propagation.MANDATORY)
  Prepared forStart(Graph graph, VersionContext version, String requirementId) {
    return forStart(graph, version, requirementId, List.of());
  }

  /** As above for a part of the standard ({@link RunBatches}); an empty list means all of it. */
  @Transactional(propagation = Propagation.MANDATORY)
  Prepared forStart(Graph graph, VersionContext version, String requirementId, List<String> batch) {
    Map<String, String> input = new LinkedHashMap<>();
    Map<String, String> audit = new LinkedHashMap<>();
    if (!batch.isEmpty()) {
      input.put(REQUIREMENT_IDS, String.join(",", batch));
      audit.put("inputBatch", String.valueOf(batch.size()));
    }
    if (requirementId != null) {
      input.put("requirementId", requirementId);
    }
    if (graph == Graph.VERIFICATION) {
      // The second opinion reads the same evidence as the first, for its one requirement.
      Readable found = readable(version, requirementId);
      List<UUID> own =
          found.ids().stream().sorted(java.util.Comparator.comparing(UUID::toString)).toList();
      if (!own.isEmpty()) {
        input.put(
            EVIDENCE_IDS,
            String.join(",", own.stream().limit(MAX_PER_REQUIREMENT).map(UUID::toString).toList()));
      }
      boolean cut = own.size() > MAX_PER_REQUIREMENT || found.leftOut() > 0;
      if (cut) {
        input.put(EVIDENCE_TRUNCATED, requirementId);
      }
      audit.put("inputEvidence", String.valueOf(Math.min(own.size(), MAX_PER_REQUIREMENT)));
      audit.put("inputTruncated", String.valueOf(cut));
      audit.put("inputFromLinked", String.valueOf(found.leftOut()));
    }
    if (graph == Graph.DISCOVERY) {
      // Any accepted evidence may show a fact, whatever its requirement; a few pieces are enough,
      // and a fact that is not found there is asked for.
      List<UUID> some = new ArrayList<>();
      boolean cut = false;
      for (Map<String, Object> row : statuses.export(version.versionId(), version.versionNo())) {
        Readable found = readable(version, String.valueOf(row.get("requirementId")));
        cut |= found.leftOut() > 0;
        for (UUID id :
            found.ids().stream().sorted(java.util.Comparator.comparing(UUID::toString)).toList()) {
          if (some.contains(id)) {
            continue;
          }
          if (some.size() == MAX_FOR_DISCOVERY) {
            cut = true;
            break;
          }
          some.add(id);
        }
      }
      if (!some.isEmpty()) {
        input.put(EVIDENCE_IDS, String.join(",", some.stream().map(UUID::toString).toList()));
      }
      audit.put("inputEvidence", String.valueOf(some.size()));
      audit.put("inputTruncated", String.valueOf(cut));
    }
    if (graph == Graph.VALIDATION_GAPS) {
      Selection selection = evidenceFor(version, batch);
      if (!selection.ids().isEmpty()) {
        input.put(
            EVIDENCE_IDS, String.join(",", selection.ids().stream().map(UUID::toString).toList()));
      }
      List<String> listed = new ArrayList<>();
      int length = 0;
      for (String requirement : selection.cut()) {
        int added = requirement.length() + (listed.isEmpty() ? 0 : 1);
        if (length + added > TRUNCATED_BUDGET) {
          break;
        }
        listed.add(requirement);
        length += added;
      }
      if (!listed.isEmpty()) {
        input.put(EVIDENCE_TRUNCATED, String.join(",", listed));
      }
      if (listed.size() < selection.cut().size()) {
        input.put(
            EVIDENCE_TRUNCATED_OVERFLOW, String.valueOf(selection.cut().size() - listed.size()));
      }
      audit.put("inputEvidence", String.valueOf(selection.ids().size()));
      audit.put("inputTruncatedRequirements", String.valueOf(selection.cut().size()));
      audit.put("inputRequirements", String.valueOf(selection.requirements()));
      audit.put("inputTruncated", String.valueOf(selection.truncated()));
    }
    return new Prepared(input, audit);
  }

  /**
   * The evidence ids of the version's validated requirements, capped as described above. The
   * selection mirrors how the AI service indexes them (security review 1.6b L1): it reads the ids
   * in input order and gives each requirement the first {@value #MAX_PER_REQUIREMENT} that map to
   * it, so an id already chosen for an earlier requirement counts towards a later one's share.
   * Within a requirement new ids are taken in ascending order of their text form (L2).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Selection evidenceFor(VersionContext version) {
    return evidenceFor(version, List.of());
  }

  private Selection evidenceFor(VersionContext version, List<String> batch) {
    Set<UUID> chosen = new LinkedHashSet<>();
    List<String> cut = new ArrayList<>();
    int requirements = 0;
    boolean truncated = false;
    for (Map<String, Object> row : statuses.export(version.versionId(), version.versionNo())) {
      if (!VALIDATED.contains(String.valueOf(row.get("applicability")))
          || !batch.isEmpty() && !batch.contains(String.valueOf(row.get("requirementId")))) {
        continue;
      }
      if (requirements >= MAX_REQUIREMENTS) {
        // Beyond the graph's batch: the AI service does not validate it in this run.
        truncated = true;
        break;
      }
      requirements++;
      String requirementId = String.valueOf(row.get("requirementId"));
      Readable found = readable(version, requirementId);
      Set<UUID> mapped = found.ids();
      int share = (int) mapped.stream().filter(chosen::contains).count();
      List<UUID> fresh = new ArrayList<>();
      for (UUID id : mapped) {
        if (!chosen.contains(id)) {
          fresh.add(id);
        }
      }
      fresh.sort(java.util.Comparator.comparing(UUID::toString));
      for (UUID id : fresh) {
        if (share >= MAX_PER_REQUIREMENT || chosen.size() >= MAX_TOTAL) {
          break;
        }
        chosen.add(id);
        share++;
      }
      if (share < Math.min(MAX_PER_REQUIREMENT, mapped.size()) || found.leftOut() > 0) {
        // This requirement has current evidence the run was not given: the total cap, or it
        // belongs to a linked assessment.
        truncated = true;
        cut.add(requirementId);
      }
    }
    return new Selection(List.copyOf(chosen), requirements, cut, truncated);
  }
}
