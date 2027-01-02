package com.psc.core.agentrun;

import java.util.List;
import java.util.UUID;

/**
 * AI runs Core starts by itself in an assessment it leads (ADR-0025 amendment 9), in the name of
 * the bound person and with the same checks as a run started by hand. Only for the orchestration
 * module (ArchUnit).
 */
public interface LedRuns {

  /** What the AI can do, each for everything that is due and nothing twice. */
  enum Work {
    /** Read new messages and evidence. */
    DISCOVERY,
    /** Propose scope and applicability. */
    SCOPING,
    /** Say which evidence and tests the applicable requirements need. */
    PLANNING,
    /** Judge the evidence of each requirement. */
    VALIDATION,
    /** A second opinion on each conclusive judgement of the AI. */
    SECOND_OPINION,
    /** Write the texts of the report draft. */
    REPORTING
  }

  /** How it stands after {@link #proceed}. */
  enum Outcome {
    /** Everything is done or left to a person. */
    NOTHING_LEFT,
    WORKING,
    /** A limit of the company is reached. */
    NO_ROOM,
    /** The money for the AI is used up; that changes slowly. */
    NO_MONEY,
    /**
     * One run after the other ended early. No more is started until a person switches it on again.
     */
    KEEPS_FAILING,
    /** The AI service does not answer. */
    UNAVAILABLE,
    /** A run that somebody else started has to end first. */
    OTHER_RUN
  }

  /**
   * How far the judgement of the requirements has come. The five numbers add up to {@code total}.
   *
   * @param judged by the AI or a person, whatever the result
   * @param leftToPerson the AI could not judge them
   * @param waiting applicable and not dealt with yet
   * @param undetermined nobody has said whether they apply
   */
  record Progress(
      int total,
      int judged,
      int leftToPerson,
      int waiting,
      int undetermined,
      int notApplicable,
      List<String> forPerson) {

    public Progress {
      forPerson = List.copyOf(forPerson);
    }
  }

  /** False when no AI is connected. */
  boolean available();

  /** Starts or continues the next run if one is due. Outside any transaction. */
  Outcome proceed(UUID assessmentId, UUID versionId, Work work);

  Progress progress(UUID versionId);
}
