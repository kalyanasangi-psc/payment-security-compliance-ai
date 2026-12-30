package com.psc.core.notification;

import java.util.Locale;
import java.util.Optional;

/** What a notice is about, with its fixed texts. */
public enum NoticeKind {
  REVIEW_WAITING("A decision waits for you", false),
  REVIEW_DECIDED("A decision you asked for was made", false),
  EVIDENCE_REQUESTED("You were asked for evidence", false),
  FILE_REFUSED("A file you uploaded was not accepted", false),
  MEASURE_ASSIGNED("You are responsible for a measure", false),
  AI_RUN_FINISHED("An AI run you started has finished", false),
  AI_RUN_ATTENTION("An AI run you started stopped before it was done", false),
  DUE_SOON("Something you are responsible for is due soon", false),
  OVERDUE("Something you are responsible for is overdue", false),
  LIMIT_NEAR("Your company has used most of one of its limits", false),
  LIMIT_REACHED("Your company has reached one of its limits", false),
  CONNECTION_PAUSED(
      "A connection to one of your systems was paused after failing three times", false),
  LOOK_AGAIN("An assessment needs another look", false),
  ASSESSOR_NOTE("There is a new note on a requirement", false),
  KEY_SUSPENDED("One of your security keys was suspended", true),
  RECOVERY_REQUESTED("Somebody asks to replace their security keys", true),
  /** By email only: the invited person has no place in the company yet. */
  INVITATION("You were invited", true);

  private final String text;
  private final boolean security;

  NoticeKind(String text, boolean security) {
    this.text = text;
    this.security = security;
  }

  /** API and database name, for example {@code review_waiting}. */
  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  public String text() {
    return text;
  }

  /** Emails of these kinds cannot be switched off and are never held back. */
  public boolean security() {
    return security;
  }

  public static Optional<NoticeKind> fromCode(String code) {
    for (NoticeKind kind : values()) {
      if (kind.code().equals(code)) {
        return Optional.of(kind);
      }
    }
    return Optional.empty();
  }
}
