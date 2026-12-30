package com.psc.core.findings;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Measures, for other modules. */
public interface Remediations {

  /**
   * @param measures how many were taken over
   * @param left requirements with an open measure that the new version does not have
   */
  record Carried(int measures, List<String> left) {

    public Carried {
      left = List.copyOf(left);
    }
  }

  /**
   * Takes the measures that are not closed over into a new version of the assessment, with when
   * they opened and who was involved. A requirement the new version no longer has is left out; its
   * measure stays readable in the earlier version.
   */
  Carried carryOver(VersionContext from, VersionContext to);

  /** A measure as a report shows it; {@code proofWithdrawn}: closed, but it no longer counts. */
  record Reported(
      UUID remediationId,
      String requirementId,
      String gapClass,
      String recommendation,
      String securityImpact,
      String priority,
      List<String> affectedComponents,
      UUID ownerUserId,
      LocalDate dueDate,
      boolean retestRequired,
      String status,
      boolean proofWithdrawn,
      List<UUID> proof,
      OffsetDateTime openedAt,
      OffsetDateTime closedAt,
      long rowVersion) {

    public Reported {
      affectedComponents = List.copyOf(affectedComponents);
      proof = List.copyOf(proof);
    }
  }

  /** Every measure of a version, by due date. The caller checks who may see them. */
  List<Reported> all(UUID versionId);
}
