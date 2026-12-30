package com.psc.pack.validate;

import com.psc.pack.bundle.Bundle;
import com.psc.pack.json.CanonicalJson;
import com.psc.pack.model.Issue;
import com.psc.pack.schema.PackSchemas;
import com.psc.pack.semver.Semver;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/**
 * The common control library (FR-MULTI-02, ADR-0035): which requirements of different standards
 * look at the same control. A mapping lets evidence be offered to another standard; it never makes
 * it count there. Pure: no I/O.
 */
public final class ControlLibrary {

  /** The versions of a pack there are, each with the requirements that can be assessed. */
  @FunctionalInterface
  public interface Packs {
    Map<String, Set<String>> assessableByVersion(String packId);
  }

  private ControlLibrary() {}

  /** Hex SHA-256 of the canonical form. */
  public static String sha256(JsonNode library) {
    return Bundle.sha256Hex(CanonicalJson.canonicalize(library).getBytes(StandardCharsets.UTF_8));
  }

  /** The requirements of a catalogue that can be assessed. */
  public static Set<String> assessable(JsonNode catalogue) {
    Set<String> ids = new TreeSet<>();
    for (JsonNode r : catalogue.path("requirements")) {
      if (r.path("assessable").asBoolean(true)) {
        ids.add(r.path("requirementId").asString(""));
      }
    }
    return ids;
  }

  /**
   * Schema, two approvals, and every mapping against every pack version it is meant for: at least
   * one must exist, and the requirement must be there and assessable in each.
   */
  public static List<Issue> validate(
      String file, JsonNode library, PackSchemas schemas, Packs packs) {
    List<Issue> issues = new ArrayList<>(schemas.validate("control-library", file, library));
    if (!issues.isEmpty()) {
      return issues;
    }
    PackValidator.checkApproval(file, "control library", library.path("approval"), issues);
    Set<String> controls = new HashSet<>();
    for (JsonNode control : library.path("controls")) {
      String id = control.path("controlId").asString("");
      if (!controls.add(id)) {
        issues.add(Issue.of("DUPLICATE_ID", file, "control " + id + " is there twice"));
      }
      checkMappings(file, id, control.path("mappings"), packs, issues);
    }
    return issues;
  }

  private static void checkMappings(
      String file, String control, JsonNode mappings, Packs packs, List<Issue> issues) {
    Set<String> packIds = new HashSet<>();
    // Which requirement of which version was named already: two ranges may not overlap.
    Set<String> named = new HashSet<>();
    for (JsonNode m : mappings) {
      String packId = m.path("packId").asString("");
      String requirement = m.path("requirementId").asString("");
      String range = m.path("packVersions").asString("");
      String what = control + ": " + packId + " " + range + " " + requirement;
      packIds.add(packId);
      boolean found = false;
      for (Map.Entry<String, Set<String>> version : packs.assessableByVersion(packId).entrySet()) {
        try {
          if (!Semver.satisfies(version.getKey(), range)) {
            continue;
          }
        } catch (IllegalArgumentException e) {
          issues.add(Issue.of("VERSION_RANGE", file, what + " has an unsupported version range"));
          return;
        }
        found = true;
        if (!version.getValue().contains(requirement)) {
          issues.add(
              Issue.of(
                  "UNKNOWN_REQUIREMENT",
                  file,
                  what + " is not an assessable requirement of version " + version.getKey()));
        } else if (!named.add(packId + "@" + version.getKey() + "#" + requirement)) {
          issues.add(Issue.of("DUPLICATE_ID", file, what + " is mapped twice"));
        }
      }
      if (!found) {
        issues.add(Issue.of("UNKNOWN_PACK", file, what + " matches no known pack version"));
      }
    }
    if (packIds.size() < 2) {
      issues.add(Issue.of("ONE_STANDARD", file, control + " needs requirements of two standards"));
    }
  }
}
