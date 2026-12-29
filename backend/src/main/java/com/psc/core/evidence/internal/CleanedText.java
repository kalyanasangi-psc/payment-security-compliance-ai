package com.psc.core.evidence.internal;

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

  /** More text than this is not shown at all: a part of a file could mislead. */
  static final int MIN_QUOTE = 8;

  static final int MAX_CHARACTERS = 200 * PAGE;

  private CleanedText() {}

  /** The pages, at least one. Throws IllegalArgumentException if the document has another shape. */
  static List<String> pages(JsonMapper json, byte[] document) {
    return pages(json, document, true);
  }

  /** The pages with or without the names of the document's parts, which may be file names. */
  static List<String> pages(JsonMapper json, byte[] document, boolean names) {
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
      if (several) {
        text.append("[").append(unit.path("name").asString("")).append("]\n");
      }
      append(json, text, unit.path("format").asString(""), unit.path("content"));
      text.append('\n');
      if (text.length() > MAX_CHARACTERS) {
        throw new IllegalArgumentException("too much text");
      }
    }
    return split(text.toString().stripTrailing());
  }

  /**
   * The number of the page on which the quote starts, or 0. Spaces and line breaks count as one
   * space, so that a quote may go over the end of a line or of a page. A quote says something only
   * if it is made of whole words and is at least {@value #MIN_QUOTE} characters long or a whole
   * line: single letters and parts of words stand in any text.
   */
  static int locate(List<String> pages, String quote) {
    String wanted = oneLine(quote);
    if (wanted.isEmpty()
        || (wanted.codePointCount(0, wanted.length()) < MIN_QUOTE
            && pages.stream()
                .flatMap(String::lines)
                .noneMatch(line -> oneLine(line).equals(wanted)))) {
      return 0;
    }
    for (int i = 0; i < pages.size(); i++) {
      if (stands(oneLine(pages.get(i)), wanted)) {
        return i + 1;
      }
    }
    for (int i = 0; i + 1 < pages.size(); i++) {
      if (stands(oneLine(pages.get(i) + pages.get(i + 1)), wanted)) {
        return i + 1;
      }
    }
    return 0;
  }

  /** Whether the words stand in the text, not as a part of longer words. */
  private static boolean stands(String text, String wanted) {
    for (int at = text.indexOf(wanted); at >= 0; at = text.indexOf(wanted, at + 1)) {
      int end = at + wanted.length();
      boolean starts =
          at == 0
              || !Character.isLetterOrDigit(text.codePointBefore(at))
              || !Character.isLetterOrDigit(text.codePointAt(at));
      boolean ends =
          end == text.length()
              || !Character.isLetterOrDigit(text.codePointBefore(end))
              || !Character.isLetterOrDigit(text.codePointAt(end));
      if (starts && ends) {
        return true;
      }
    }
    return false;
  }

  private static String oneLine(String text) {
    return text.replaceAll("\\s+", " ").strip();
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
    List<String> pages = new ArrayList<>();
    int from = 0;
    while (text.length() - from > PAGE) {
      int line = text.lastIndexOf('\n', from + PAGE - 1);
      int to = line > from ? line + 1 : from + PAGE;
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
