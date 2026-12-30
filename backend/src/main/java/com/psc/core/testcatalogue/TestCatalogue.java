package com.psc.core.testcatalogue;

import com.psc.core.packregistry.PackCatalogue.TestDefinition;
import com.psc.core.packregistry.PackCatalogue.TestProfile;
import java.util.List;
import java.util.UUID;

/** The tests of a pack with the tool that would run each. */
public interface TestCatalogue {

  /**
   * A tool that is switched on.
   *
   * @param version the only one that runs
   * @param image its image by fingerprint; null for our own check, whose image is built here
   */
  record Tool(String toolId, String name, String version, String image) {}

  /**
   * @param tool the first of the pack's tools that is switched on, or null
   * @param profiles the harmless profiles; attacking ones are not offered
   * @param unavailable why the platform cannot run the test, or null
   */
  record CatalogueTest(
      TestDefinition definition, Tool tool, List<TestProfile> profiles, String unavailable) {

    public CatalogueTest {
      profiles = List.copyOf(profiles);
    }

    public String testId() {
      return definition.testId();
    }
  }

  /** Of a verified pack version, in the pack's order. */
  List<CatalogueTest> tests(UUID packVersionId);
}
