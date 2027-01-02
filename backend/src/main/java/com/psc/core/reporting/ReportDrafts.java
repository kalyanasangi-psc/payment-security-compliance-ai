package com.psc.core.reporting;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.UUID;

/**
 * The draft of the report and the words an AI may add to it (FR-REP-01, ADR-0025 amendment 9).
 * Results, numbers and lists come from the stored data only. The AI writes short texts, and every
 * number in them is put in by Core: the AI names the number it means.
 */
public interface ReportDrafts {

  /**
   * A number a text may contain.
   *
   * @param name what the AI writes in its place, in curly brackets
   */
  record Count(String name, String label, long value) {}

  /**
   * A requirement with a gap.
   *
   * @param measure the state of its measure, or null without one
   */
  record Gap(String requirementId, String title, boolean critical, String gap, String measure) {}

  /**
   * What there is to write about: no words of the customer, nothing of a single file.
   *
   * @param results stands for exactly these results; a text names it
   * @param gaps the first of them; their number is among the counts
   * @param more there are gaps that are not listed
   */
  record Basis(String results, List<Count> counts, List<Gap> gaps, boolean more) {

    public Basis {
      counts = List.copyOf(counts);
      gaps = List.copyOf(gaps);
    }
  }

  Basis basis(VersionContext version);

  /**
   * Keeps a text of the AI about {@code results}; reports of these results show it, marked as
   * written by an AI. Refuses it if the results have changed since, if it states a number or a
   * judgement itself, and if it names an unknown count or a requirement without a gap.
   */
  UUID keepText(VersionContext version, UUID runId, String results, String part, String text);

  /** Whether there is such a text about the present results. */
  boolean described(VersionContext version);

  /**
   * Makes the draft the final review starts from, unless there is one of the present results or
   * this is no longer the current version.
   */
  void make(UUID assessmentId, UUID versionId);
}
