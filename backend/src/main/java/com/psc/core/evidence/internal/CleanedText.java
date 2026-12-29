package com.psc.core.evidence.internal;

import com.psc.core.evidence.EvidenceTexts;
import com.psc.core.shared.text.Quotes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The cleaned document of the pipeline ({@code {format, units: [{name, format, content}]}}) as
 * plain text in pages. The text comes from an uploaded file: data to show, never instructions or
 * markup.
 */
final class CleanedText {

  /** Characters of a page; a page ends at the end of a line where there is one. */
  static final int PAGE = 20_000;

  /** Characters of a piece for searching. */
  static final int PIECE = 1_200;

  /** More text than this is not shown at all: a part of a file could mislead. */
  static final int MAX_CHARACTERS = 200 * PAGE;

  private CleanedText() {}

  /** The pages, at least one. Throws IllegalArgumentException if the document has another shape. */
  static List<String> pages(JsonMapper json, byte[] document) {
    return pages(json, document, true);
  }

  /** The pages with or without the names of the document's parts, which may be file names. */
  static List<String> pages(JsonMapper json, byte[] document, boolean names) {
    return split(text(json, document, names, new ArrayList<>()));
  }

  /**
   * The text in pieces for searching, each with the page a person finds it on, without the names of
   * the document's parts. A piece ends at the end of a line where there is one.
   */
  static List<EvidenceTexts.Piece> pieces(JsonMapper json, byte[] document) {
    List<int[]> names = new ArrayList<>();
    List<String> pages = split(text(json, document, true, names));
    List<EvidenceTexts.Piece> pieces = new ArrayList<>();
    int start = 0;
    for (int i = 0; i < pages.size(); i++) {
      String page = pages.get(i);
      int at = start;
      for (int[] name : names) { // in the order of the text
        if (name[1] > at && name[0] < start + page.length()) {
          cut(page.substring(at - start, Math.max(at, name[0]) - start), i + 1, pieces);
          at = Math.min(name[1], start + page.length());
        }
      }
      cut(page.substring(at - start), i + 1, pieces);
      start += page.length();
    }
    return pieces;
  }

  private static void cut(String text, int page, List<EvidenceTexts.Piece> pieces) {
    for (String piece : split(text, PIECE)) {
      if (!piece.isBlank()) {
        pieces.add(new EvidenceTexts.Piece(page, piece.strip()));
      }
    }
  }

  private static String text(JsonMapper json, byte[] document, boolean names, List<int[]> namesAt) {
    JsonNode root;
    try {
      root = json.readTree(new String(document, StandardCharsets.UTF_8));
    } catch (JacksonException e) {
      throw new IllegalArgumentException("not a cleaned document");
    }
    if (!root.path("units").isArray()) {
      throw new IllegalArgumentException("not a cleaned document");
    }
    StringBuilder text = new StringBuilder();
    boolean several = names && root.path("units").size() > 1;
    for (JsonNode unit : root.path("units")) {
      int before = text.length();
      if (several) {
        text.append("[").append(unit.path("name").asString("")).append("]\n");
        namesAt.add(new int[] {before, text.length()});
      }
      append(json, text, unit.path("format").asString(""), unit.path("content"));
      text.append('\n');
      if (text.length() > MAX_CHARACTERS) {
        throw new IllegalArgumentException("too much text");
      }
    }
    return text.toString().stripTrailing();
  }

  /**
   * The number of the page on which the quote starts, or 0. Spaces and line breaks count as one
   * space, so that a quote may go over the end of a line or of a page. What counts as a quote:
   * {@link Quotes}.
   */
  static int locate(List<String> pages, String quote) {
    String wanted = Quotes.oneLine(quote);
    if (wanted.isEmpty()
        || (!Quotes.longEnough(wanted)
            && pages.stream().noneMatch(page -> Quotes.isLine(page, wanted)))) {
      return 0;
    }
    for (int i = 0; i < pages.size(); i++) {
      if (Quotes.inWords(Quotes.oneLine(pages.get(i)), wanted)) {
        return i + 1;
      }
    }
    for (int i = 0; i + 1 < pages.size(); i++) {
      if (Quotes.inWords(Quotes.oneLine(pages.get(i) + pages.get(i + 1)), wanted)) {
        return i + 1;
      }
    }
    return 0;
  }

  private static void append(JsonMapper json, StringBuilder text, String format, JsonNode content) {
    switch (format) {
      case "text" -> text.append(content.asString("")).append('\n');
      case "csv" -> {
        for (JsonNode row : content) {
          List<String> cells = new ArrayList<>();
          row.forEach(cell -> cells.add(cell.asString("")));
          text.append(String.join(" | ", cells)).append('\n');
        }
      }
      case "xml" -> {
        for (JsonNode item : content) {
          item.properties()
              .forEach(e ->
                  text.append(e.getKey())
                      .append(": ")
                      .append(e.getValue().asString(""))
                      .append('\n'));
        }
      }
      case "json" ->
          text.append(json.writerWithDefaultPrettyPrinter().writeValueAsString(content))
              .append('\n');
      default -> throw new IllegalArgumentException("not a cleaned document");
    }
  }

  private static List<String> split(String text) {
    return split(text, PAGE);
  }

  private static List<String> split(String text, int size) {
    List<String> pages = new ArrayList<>();
    int from = 0;
    while (text.length() - from > size) {
      int line = text.lastIndexOf('\n', from + size - 1);
      int to = line > from ? line + 1 : from + size;
      if (Character.isHighSurrogate(text.charAt(to - 1))) {
        to--;
      }
      pages.add(text.substring(from, to));
      from = to;
    }
    pages.add(text.substring(from));
    return pages;
  }
}
