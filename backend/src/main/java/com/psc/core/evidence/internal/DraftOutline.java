package com.psc.core.evidence.internal;

import com.psc.core.architecture.Architectures;
import com.psc.core.architecture.Architectures.Component;
import com.psc.core.packregistry.PackCatalogue.Question;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A text to start a draft from, by fixed rules and without any AI: what people confirmed about the
 * environment, and "To be completed" for everything else.
 */
final class DraftOutline {

  static final String GAP = "To be completed";

  /** Leaves room for the person's own words within the longest draft. */
  static final int MAX_LENGTH = 40_000;

  /** What a document of the kind has to say; nobody has said it yet. */
  private static final Map<String, List<String>> SECTIONS =
      Map.of(
          "policy", List.of("Purpose", "Rules", "Responsibilities", "Review of this policy"),
          "procedure", List.of("Purpose", "Steps", "Responsibilities", "Records to keep"),
          "diagram", List.of("What the diagram shows", "Boundaries"),
          "control_description",
              List.of("Objective", "How the control works", "Who operates it", "How it is checked"),
          "questionnaire", List.of("Who answers", "Further questions"));

  private static final String COMPONENT = "component.";

  private DraftOutline() {}

  /** {@code architecture} is null before the assessment rests on a confirmed version. */
  static String of(
      String kind,
      Architectures.Confirmed architecture,
      List<Component> components,
      List<Question> questions,
      ObjectNode environment,
      Map<String, ObjectNode> componentFacts) {
    List<String> lines = new ArrayList<>();
    for (String section : SECTIONS.get(kind)) {
      section(lines, section, List.of());
    }
    section(
        lines,
        architecture == null
            ? "Components"
            : "Components (confirmed architecture, version " + architecture.versionNo() + ")",
        components.stream().map(c -> c.name() + " (" + words(c.type()) + ")").toList());
    section(lines, "Connections", connections(components));
    section(
        lines,
        "Kinds of data",
        components.stream()
            .filter(c -> !c.dataTypes().isEmpty())
            .map(c ->
                c.name()
                    + ": "
                    + String.join(", ", c.dataTypes().stream().map(DraftOutline::words).toList()))
            .toList());
    section(lines, "Confirmed facts", facts(questions, environment, componentFacts));
    return fitting(lines);
  }

  private static List<String> connections(List<Component> components) {
    TreeSet<String> pairs = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (Component c : components) {
      for (String other : c.connectedTo()) {
        boolean first = c.name().compareToIgnoreCase(other) <= 0;
        pairs.add((first ? c.name() : other) + " and " + (first ? other : c.name()));
      }
    }
    return List.copyOf(pairs);
  }

  /** Every question of the pack, so that what nobody confirmed shows as a gap. */
  private static List<String> facts(
      List<Question> questions, ObjectNode environment, Map<String, ObjectNode> components) {
    List<String> lines = new ArrayList<>();
    for (Question q : questions) {
      String name = q.fact().substring(q.fact().indexOf('.') + 1);
      if (!q.fact().startsWith(COMPONENT)) {
        lines.add(q.text() + " " + answer(environment.path(name)));
      } else if (components.isEmpty()) {
        lines.add(q.text() + " " + GAP);
      } else {
        components.forEach((component, facts) ->
            lines.add(component + ": " + q.text() + " " + answer(facts.path(name))));
      }
    }
    return lines;
  }

  private static String answer(JsonNode value) {
    if (value.isMissingNode() || value.isNull()) {
      return GAP;
    }
    return value.isBoolean() ? value.asBoolean() ? "Yes" : "No" : value.asString();
  }

  private static void section(List<String> lines, String heading, List<String> entries) {
    lines.add("## " + heading);
    lines.add("");
    if (entries.isEmpty()) {
      lines.add(GAP);
    }
    entries.forEach(e -> lines.add("- " + e));
    lines.add("");
  }

  /** A large environment does not fit; the text says so where it ends. */
  private static String fitting(List<String> lines) {
    StringBuilder text = new StringBuilder();
    for (String line : lines) {
      if (text.length() + line.length() > MAX_LENGTH) {
        return text.append("\n").append(GAP).append(": the rest did not fit here").toString();
      }
      text.append(line).append('\n');
    }
    return text.toString().strip();
  }

  private static String words(String identifier) {
    return identifier.replace('_', ' ');
  }
}
