package com.psc.core.assessment;

import java.util.UUID;

/** Port of the testing module: brings the testing state of the requirements up to date. */
public interface TestPreparation {

  /**
   * Records for every requirement of an open version whether a security test is needed and where it
   * stands, so that the lifecycle leaves out no test the pack asks for.
   */
  void refresh(UUID versionId);

  /** Ends the permission for tests of a version that closes. It works without the pack. */
  void close(UUID versionId);
}
