package com.psc.core.orchestration.internal;

import com.psc.core.support.Fixtures;
import org.springframework.context.ApplicationContext;

/** Looks at one led assessment now; the schedule is off in tests. */
public final class LeadTicks {

  private LeadTicks() {}

  private static final String CURRENT =
      "(SELECT v.id FROM psc.assessment_version v JOIN psc.assessment a ON a.id = v.assessment_id"
          + " AND v.version_no = a.current_version_no WHERE a.id = ?::uuid)";

  /** One look; returns what the assessment waits for then. */
  public static String look(ApplicationContext core, String assessment) {
    Fixtures.asBefore(
        "UPDATE psc.assessment_lead SET due_at = '-infinity' WHERE version_id = " + CURRENT,
        assessment);
    core.getBean(Leader.class).once();
    return waiting(assessment);
  }

  /** Looks until it waits for a person, or for an AI run that is going on. */
  public static String settle(ApplicationContext core, String assessment) {
    for (int i = 0; i < 60; i++) {
      String waiting = look(core, assessment);
      if (!"ai_working".equals(waiting) || running(assessment)) {
        return waiting;
      }
    }
    throw new AssertionError("does not settle: " + state(assessment));
  }

  private static boolean running(String assessment) {
    return Fixtures.count(
            "SELECT count(*) FROM psc.agent_run WHERE assessment_id = ?::uuid"
                + " AND status = 'running'",
            assessment)
        > 0;
  }

  public static String waiting(String assessment) {
    return Fixtures.text(
        "SELECT coalesce(waiting, '-') FROM psc.assessment_lead WHERE version_id = " + CURRENT,
        assessment);
  }

  public static String state(String assessment) {
    return Fixtures.text(
        "SELECT lifecycle_state FROM psc.assessment_version WHERE id = " + CURRENT, assessment);
  }
}
