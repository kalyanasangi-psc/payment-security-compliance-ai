package com.psc.core.commoncontrols;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What two linked assessments have in common, in the caller's tenant (RLS). Callers check that the
 * assessment they start from is visible; a linked one belongs to the same product and environment.
 */
public interface CommonControls {

  /** A requirement of the linked assessment and the control that both sides have in common. */
  record Common(String requirementId, String controlId, String title) {}

  /**
   * An evidence definition of a linked assessment whose requirements share a control with the
   * requirements that were asked about; {@code common} has only those that do.
   */
  record Match(
      UUID libraryVersionId,
      VersionContext version,
      String assessmentName,
      String packId,
      String definitionId,
      String title,
      List<Common> common) {

    public Match {
      common = List.copyOf(common);
    }
  }

  /**
   * The definitions of linked, open assessments that look at the same controls as these
   * requirements, if an uploaded file or the given source may answer them. Whether a requirement
   * still expects evidence is for the caller to check.
   *
   * @param provider the system the evidence comes from, or null for an uploaded file
   */
  List<Match> matches(VersionContext version, List<String> requirementIds, String provider);

  /** The assessments linked with this one. */
  List<UUID> linked(UUID assessmentId);

  /** Titles of controls as that version of the library names them. */
  List<String> titles(UUID libraryVersionId, List<String> controlIds);

  /** Whether the library in use is invented; empty without a library. */
  Optional<Boolean> sample();
}
