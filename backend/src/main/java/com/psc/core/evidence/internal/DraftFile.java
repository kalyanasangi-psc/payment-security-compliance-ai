package com.psc.core.evidence.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * The file of a draft. Its form never changes for stored drafts: their checksums were made with it,
 * and another form would let their files pass as evidence.
 */
final class DraftFile {

  /** On every view of a draft, and the first and last line of its file. */
  static final String LABEL = "Draft \u2014 not evidence";

  private DraftFile() {}

  static byte[] of(String kind, String title, String content, List<String> requirementIds) {
    String requirements =
        requirementIds.isEmpty() ? "" : "Requirements: " + String.join(", ", requirementIds) + "\n";
    return (LABEL
            + "\n\n# "
            + title
            + "\n\nKind: "
            + kind.replace('_', ' ')
            + "\n"
            + requirements
            + "\n"
            + content
            + "\n\n"
            + LABEL
            + "\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  static String sha256(String kind, String title, String content, List<String> requirementIds) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(of(kind, title, content, requirementIds)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
