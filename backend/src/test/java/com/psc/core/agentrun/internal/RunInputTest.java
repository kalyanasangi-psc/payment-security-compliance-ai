package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The identifiers-only run input: which evidence ids a Validation & Gaps run receives, capped. */
class RunInputTest {

  private static final VersionContext VERSION =
      new VersionContext(
          UUID.randomUUID(),
          UUID.randomUUID(),
          1,
          UUID.randomUUID(),
          "validation",
          false,
          UUID.randomUUID(),
          "1",
          0);

  private final List<Map<String, Object>> rows = new ArrayList<>();
  private final Map<String, Set<UUID>> mapped = new HashMap<>();
  private final Set<UUID> elsewhere = new HashSet<>();

  private RunInput input() {
    RequirementStatuses statuses =
        new RequirementStatuses() {
          @Override
          public List<String> evidenceNotRequested(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public boolean tracks(UUID versionId, String requirementId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Results results(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public int enumerate(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Counts counts(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public List<String> undetermined(UUID versionId, int limit) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Map<String, Conclusion> conclusions(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public List<Decided> decided(UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Set<UUID> conflicted(UUID versionId, String requirementId, String dimension) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Map<String, RequirementStatuses.Conclusion.Original> applicabilityReasons(
              UUID versionId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public List<Map<String, Object>> export(UUID versionId, int versionNo) {
            assertThat(versionId).isEqualTo(VERSION.versionId());
            return rows;
          }
        };
    EvidenceFacts facts =
        new EvidenceFacts() {
          @Override
          public List<Shown> shown(UUID versionId, String requirementId) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Optional<EvidenceBasis> basis(UUID versionId, String requirementId) {
            return Optional.ofNullable(mapped.get(requirementId))
                .map(ids ->
                    new EvidenceFacts.EvidenceBasis(
                        JsonMapper.builder().build().createObjectNode(),
                        "T2_manual_upload",
                        Set.of(),
                        false,
                        false,
                        ids,
                        Set.of()));
          }
        };
    return new RunInput(
        statuses,
        facts,
        (assessmentId, ids) -> {
          assertThat(assessmentId).isEqualTo(VERSION.assessmentId());
          Set<UUID> found = new HashSet<>(ids);
          found.retainAll(elsewhere);
          return found;
        });
  }

  private void requirement(String id, String applicability, Set<UUID> evidence) {
    rows.add(Map.of("requirementId", id, "applicability", applicability));
    if (evidence != null) {
      mapped.put(id, evidence);
    }
  }

  private static Set<UUID> ids(int n) {
    Set<UUID> out = new HashSet<>();
    for (int i = 0; i < n; i++) {
      out.add(UUID.randomUUID());
    }
    return out;
  }

  private static String text(Map<String, String> input) {
    return input.get(RunInput.EVIDENCE_IDS);
  }

  @Test
  void onlyValidatedRequirementsContributeAndScopingGetsNoEvidence() {
    UUID shared = UUID.randomUUID();
    UUID applicable = UUID.randomUUID();
    UUID conditional = UUID.randomUUID();
    requirement("R-1", "applicable", Set.of(applicable, shared));
    requirement("R-2", "not_applicable", Set.of(UUID.randomUUID()));
    requirement("R-3", "undetermined", Set.of(UUID.randomUUID()));
    requirement("R-4", "conditionally_applicable", Set.of(conditional, shared));
    requirement("R-5", "applicable", null);

    RunInput.Prepared start = input().forStart(Graph.VALIDATION_GAPS, VERSION, null);
    assertThat(start.input()).containsOnlyKeys(RunInput.EVIDENCE_IDS);
    // R-1's ids in text order, then R-4's new one.
    List<String> first = new ArrayList<>(List.of(applicable.toString(), shared.toString()));
    first.sort(null);
    assertThat(List.of(text(start.input()).split(",")))
        .containsExactly(first.get(0), first.get(1), conditional.toString());
    assertThat(start.audit())
        .containsEntry("inputEvidence", "3")
        .containsEntry("inputRequirements", "3")
        .containsEntry("inputTruncated", "false")
        .doesNotContainKey(RunInput.EVIDENCE_IDS);

    // A part of the standard brings only the evidence of its own requirements.
    Map<String, String> part =
        input().forStart(Graph.VALIDATION_GAPS, VERSION, null, List.of("R-4", "R-5")).input();
    assertThat(part).containsEntry(RunInput.REQUIREMENT_IDS, "R-4,R-5");
    assertThat(text(part).split(","))
        .containsExactlyInAnyOrder(conditional.toString(), shared.toString());

    assertThat(input().forStart(Graph.SCOPING_APPLICABILITY, VERSION, null).input()).isEmpty();
    assertThat(input().forStart(Graph.VERIFICATION, VERSION, "R-1").input())
        .containsOnly(
            Map.entry("requirementId", "R-1"),
            Map.entry(RunInput.EVIDENCE_IDS, String.join(",", first)));
    // Named when the second opinion does not get all evidence.
    requirement("R-6", "applicable", ids(RunInput.MAX_PER_REQUIREMENT + 1));
    Map<String, String> cut = input().forStart(Graph.VERIFICATION, VERSION, "R-6").input();
    assertThat(cut).containsEntry(RunInput.EVIDENCE_TRUNCATED, "R-6");
    assertThat(text(cut).split(",")).hasSize(RunInput.MAX_PER_REQUIREMENT);
  }

  @Test
  void evidenceOfALinkedAssessmentIsLeftOutAndSaidSo() {
    UUID own = UUID.randomUUID();
    UUID linked = UUID.randomUUID();
    elsewhere.add(linked);
    requirement("R-1", "applicable", Set.of(own, linked));
    requirement("R-2", "applicable", Set.of(linked));
    requirement("R-3", "applicable", Set.of(own));
    RunInput.Selection selection = input().evidenceFor(VERSION);
    assertThat(selection.ids()).containsExactly(own);
    assertThat(selection.cut()).containsExactly("R-1", "R-2");
    assertThat(selection.truncated()).isTrue();
    RunInput.Prepared second = input().forStart(Graph.VERIFICATION, VERSION, "R-2");
    assertThat(second.input())
        .containsOnly(
            Map.entry("requirementId", "R-2"), Map.entry(RunInput.EVIDENCE_TRUNCATED, "R-2"));
    assertThat(second.audit()).containsEntry("inputFromLinked", "1");
    RunInput.Prepared discovery = input().forStart(Graph.DISCOVERY, VERSION, null);
    assertThat(text(discovery.input())).isEqualTo(own.toString());
    assertThat(discovery.audit()).containsEntry("inputTruncated", "true");
  }

  @Test
  void noEvidenceMeansNoKey() {
    requirement("R-1", "applicable", null);
    RunInput.Prepared start = input().forStart(Graph.VALIDATION_GAPS, VERSION, null);
    assertThat(start.input()).isEmpty();
    assertThat(start.audit()).containsEntry("inputTruncated", "false");
  }

  @Test
  void idsAreOrderedByTheirTextNotBySignedUuidComparison() {
    UUID high = UUID.fromString("f0000000-0000-4000-8000-000000000000");
    UUID low = UUID.fromString("10000000-0000-4000-8000-000000000000");
    assertThat(high.compareTo(low)).isNegative(); // Java's signed order would put f... first
    requirement("R-1", "applicable", Set.of(high, low));
    assertThat(input().evidenceFor(VERSION).ids()).containsExactly(low, high);
  }

  @Test
  void anIdChosenEarlierCountsTowardsALaterRequirementsShareAsTheAiIndexesIt() {
    Set<UUID> first = ids(5);
    UUID shared = first.iterator().next();
    Set<UUID> second = new HashSet<>(ids(5));
    second.add(shared);
    requirement("R-1", "applicable", first);
    requirement("R-2", "applicable", second);
    List<UUID> chosen = input().evidenceFor(VERSION).ids();
    // R-2 already has the shared id, so it gets only four of its own: the AI's index for R-2 is
    // then exactly five ids, all of which Core sent.
    assertThat(chosen).hasSize(9);
    assertThat(chosen.stream().filter(second::contains).count()).isEqualTo(5);
    assertThat(input().evidenceFor(VERSION).truncated()).isFalse();
  }

  @Test
  void atMostFivePerRequirementAndAHundredInAllInPlanOrderAndTruncationIsReported() {
    for (int i = 0; i < 40; i++) {
      requirement("R-" + i, "applicable", ids(7));
    }
    RunInput.Selection selection = input().evidenceFor(VERSION);
    List<UUID> chosen = selection.ids();
    assertThat(chosen).hasSize(RunInput.MAX_TOTAL).doesNotHaveDuplicates();
    // The first 20 requirements fill the cap, five each, in order, the smallest ids first.
    for (int i = 0; i < 20; i++) {
      List<UUID> own = new ArrayList<>(mapped.get("R-" + i));
      own.sort(java.util.Comparator.comparing(UUID::toString));
      assertThat(chosen.subList(i * 5, i * 5 + 5)).containsExactlyElementsOf(own.subList(0, 5));
    }
    assertThat(chosen).doesNotContainAnyElementsOf(mapped.get("R-20"));
    assertThat(selection.truncated()).isTrue();
    assertThat(selection.requirements()).isEqualTo(40);
    // Requirements 20 to 39 got none of their evidence: named, in plan order, for review.
    List<String> cut = new ArrayList<>();
    for (int i = 20; i < 40; i++) {
      cut.add("R-" + i);
    }
    assertThat(selection.cut()).containsExactlyElementsOf(cut);
    RunInput.Prepared start = input().forStart(Graph.VALIDATION_GAPS, VERSION, null);
    assertThat(start.input().get(RunInput.EVIDENCE_TRUNCATED)).isEqualTo(String.join(",", cut));
    assertThat(start.input()).doesNotContainKey(RunInput.EVIDENCE_TRUNCATED_OVERFLOW);
    assertThat(start.audit())
        .containsEntry("inputTruncated", "true")
        .containsEntry("inputTruncatedRequirements", "20");
    // Five per requirement within the cap is not truncation.
    rows.clear();
    mapped.clear();
    requirement("R-0", "applicable", ids(7));
    assertThat(input().evidenceFor(VERSION).truncated()).isFalse();
    assertThat(input().forStart(Graph.VALIDATION_GAPS, VERSION, null).input())
        .containsOnlyKeys(RunInput.EVIDENCE_IDS);
    // Deterministic for the same data.
    assertThat(input().evidenceFor(VERSION)).isEqualTo(input().evidenceFor(VERSION));
  }

  @Test
  void onlyTheValidatedRequirementsOfTheGraphsBatchCount() {
    int beyond = RunInput.MAX_REQUIREMENTS + 50;
    for (int i = 0; i < beyond; i++) {
      // Rows that are not validated never count towards the batch.
      requirement("N-" + i, "not_applicable", ids(1));
      int last = RunInput.MAX_REQUIREMENTS - 1;
      requirement("R-" + i, "applicable", i == last || i > last ? ids(1) : null);
    }
    RunInput.Selection selection = input().evidenceFor(VERSION);
    assertThat(selection.ids())
        .containsExactlyElementsOf(mapped.get("R-" + (RunInput.MAX_REQUIREMENTS - 1)));
    assertThat(selection.requirements()).isEqualTo(RunInput.MAX_REQUIREMENTS);
    // Validated requirements beyond the graph's batch are reported.
    assertThat(selection.truncated()).isTrue();
  }

  @Test
  void onlyRequirementsWhoseEvidenceDidNotFitAreNamed() {
    // 95 ids for A-*, B-0 has nothing mapped, C-0 gets its full share of 5 (the last of the 100),
    // D-0 gets none of its evidence.
    for (int i = 0; i < 19; i++) {
      requirement("A-" + i, "applicable", ids(5));
    }
    requirement("B-0", "applicable", null);
    requirement("C-0", "applicable", ids(7)); // gets the last 5 of the 100
    requirement("D-0", "applicable", ids(3)); // gets none
    RunInput.Selection selection = input().evidenceFor(VERSION);
    assertThat(selection.ids()).hasSize(RunInput.MAX_TOTAL);
    assertThat(selection.cut()).containsExactly("D-0");
  }

  @Test
  void cutRequirementsBeyondTheBudgetAreCountedAndTheAiTreatsTheRestAsCut() {
    String pad = "x".repeat(90);
    for (int i = 0; i < RunInput.MAX_REQUIREMENTS; i++) {
      requirement(String.format("R%04d-%s", i, pad), "applicable", ids(1));
    }
    RunInput.Selection selection = input().evidenceFor(VERSION);
    int cut = RunInput.MAX_REQUIREMENTS - RunInput.MAX_TOTAL;
    assertThat(selection.cut()).hasSize(cut);
    Map<String, String> start = input().forStart(Graph.VALIDATION_GAPS, VERSION, null).input();
    String listed = start.get(RunInput.EVIDENCE_TRUNCATED);
    assertThat(listed.length()).isLessThanOrEqualTo(RunInput.TRUNCATED_BUDGET);
    List<String> names = List.of(listed.split(","));
    // The first cut requirements in plan order, then a count of the rest.
    assertThat(names).containsExactlyElementsOf(selection.cut().subList(0, names.size()));
    assertThat(start.get(RunInput.EVIDENCE_TRUNCATED_OVERFLOW))
        .isEqualTo(String.valueOf(cut - names.size()));
    // The whole start input stays far inside the AI service's 16 KiB body limit.
    int size =
        start.entrySet().stream()
            .mapToInt(e -> e.getKey().length() + e.getValue().length() + 8)
            .sum();
    assertThat(size).isLessThan(9 * 1024);
  }
}
