package com.psc.core.testing;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;

/** The tests a requirement needs, for the AI run that looks at the plan. Starts and plans none. */
public interface RequiredTests {

  /**
   * A test of the pack for the requirement.
   *
   * @param needed what the pack's rules say; a person decides about the plan
   * @param available whether the platform has a tool for it
   */
  record RequiredTest(
      String testId, String objective, String methodology, boolean needed, boolean available) {}

  /** In the order of the pack. */
  List<RequiredTest> of(VersionContext version, String requirementId);
}
