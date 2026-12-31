package com.psc.core.shared.web;

import com.psc.core.shared.dlp.DlpRuleset;
import java.util.List;
import java.util.Map;

/** Text a person typed, before it is stored: refused if it holds card data or a secret. */
public final class StoredText {

  private StoredText() {}

  /** The refusal never repeats the text ({@code null}: nothing was typed). */
  public static void require(String text) {
    refuse(text != null && DlpRuleset.packaged().prohibited(text));
  }

  /** The same for a name or key of a thing, which may hold an identifier or fingerprint. */
  public static void requireDetail(String text) {
    refuse(text != null && DlpRuleset.packaged().prohibitedDetail(text));
  }

  private static void refuse(boolean prohibited) {
    if (prohibited) {
      String message = "The text contains data that must not be stored";
      throw ApiException.rejected(
          message, List.of(Map.of("code", "TEXT_PROHIBITED_DATA", "message", message)));
    }
  }
}
