package com.psc.core.notification.internal;

import com.psc.core.notification.NoticeKind;
import com.psc.core.shared.dlp.DlpRuleset;
import java.util.regex.Pattern;

/**
 * The finished texts. They are fixed words around at most a requirement number (in the portal) or
 * the company's name (in an email). Both come from places people write to, so a text that DLP
 * objects to is written without them.
 */
final class NoticeTexts {

  /** An email, ready to hand over. */
  record Email(String subject, String body) {}

  /** Mail programs turn these into links; the only link is the portal's. */
  private static final Pattern ADDRESS = Pattern.compile("://|@|[\\p{L}\\p{N}]\\.\\p{L}{2,}");

  private NoticeTexts() {}

  static String notice(NoticeKind kind, String requirementId) {
    if (requirementId != null) {
      String text = kind.text() + " (requirement " + requirementId + ")";
      if (clean(text)) {
        return text;
      }
    }
    return kind.text();
  }

  /** {@code link}: an address of the portal itself, without anything about the subject. */
  static Email email(NoticeKind kind, String company, String link) {
    String name = company.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", " ").strip();
    if (name.isEmpty() || ADDRESS.matcher(name).find() || !clean(body(kind, name, link))) {
      name = "your company";
    }
    return new Email(kind.text(), body(kind, name, link));
  }

  private static String body(NoticeKind kind, String company, String link) {
    return kind.text()
        + ".\n\nCompany: "
        + company
        + "\n\nSign in to see it: "
        + link
        + "\n\nThis message was sent automatically. It contains no details on purpose.\n"
        + (kind.security()
            ? "Did you not expect it? Tell your company's administrator.\n"
            : "You can choose which emails you get under Notifications in the portal.\n");
  }

  private static boolean clean(String text) {
    return DlpRuleset.packaged().clean(text).equals(text);
  }
}
