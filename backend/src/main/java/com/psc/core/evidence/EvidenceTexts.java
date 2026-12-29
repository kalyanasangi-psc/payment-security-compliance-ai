package com.psc.core.evidence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The cleaned text of evidence for the search index (FR-KNOW-04). Not for showing to anybody. */
public interface EvidenceTexts {

  /** A part of the text and the page a person finds it on. */
  record Piece(int page, String text) {}

  /**
   * The current version's text from the file whose checksum was recorded; no pieces if the file is
   * another one or cannot be shown.
   */
  record Text(
      UUID evidenceId,
      UUID evidenceVersionId,
      UUID assessmentId,
      String sha256,
      List<Piece> pieces) {

    public Text {
      pieces = List.copyOf(pieces);
    }
  }

  /**
   * The text of a record of the bound tenant.
   *
   * @throws EvidenceContent.Unavailable if the file cannot be read now
   */
  Optional<Text> current(UUID evidenceId) throws EvidenceContent.Unavailable;
}
