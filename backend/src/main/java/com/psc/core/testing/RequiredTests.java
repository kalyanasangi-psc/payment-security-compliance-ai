package com.psc.core.testing;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;

/**
 * The tests the pack asks for, for the AI run that looks at the plan and for reports. Starts none.
 */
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

  /**
   * One of the 14 things stated of each test (FR-STP-02).
   *
   * @param values codes of the pack or its words; empty if nobody has said it: shown as unknown
   */
  record Attribute(String name, List<String> values) {

    public Attribute {
      values = values.stream().filter(v -> !v.isBlank()).toList();
    }
  }

  /**
   * @param requirementIds the requirements that need it; those it is for if none does
   * @param state as in the API, for example {@code planned} or {@code not_needed}
   */
  record StatedTest(
      String testId, List<String> requirementIds, String state, List<Attribute> attributes) {

    public StatedTest {
      requirementIds = List.copyOf(requirementIds);
      attributes = List.copyOf(attributes);
    }
  }

  /** Every test of the pack, in its order, with all 14 attributes. */
  List<StatedTest> all(VersionContext version);
}
