package com.psc.core.findings;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;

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
}
