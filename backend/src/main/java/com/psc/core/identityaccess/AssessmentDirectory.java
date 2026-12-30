package com.psc.core.identityaccess;

import java.util.Set;
import java.util.UUID;

/** Which assessments the active tenant has; the assessment module answers. */
public interface AssessmentDirectory {

  boolean allExist(Set<UUID> assessmentIds);
}
