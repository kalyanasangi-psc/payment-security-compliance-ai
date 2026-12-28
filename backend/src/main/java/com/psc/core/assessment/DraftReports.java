package com.psc.core.assessment;

import java.util.UUID;

/**
 * Implemented by the reporting module: whether an assessment version has the draft report that the
 * final review starts from (LLD section 4): a gap assessment of its present results.
 */
public interface DraftReports {

  boolean exists(UUID versionId);
}
