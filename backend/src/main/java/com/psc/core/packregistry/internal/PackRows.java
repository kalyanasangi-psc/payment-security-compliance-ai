package com.psc.core.packregistry.internal;

import com.psc.pack.json.CanonicalJson;
import com.psc.pack.validate.PackContent;
import com.psc.pack.validate.PackValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The registry rows a pack version consists of, derived from its files only (FR-PACK-08). One
 * derivation is used both to install a version and to re-verify a stored one before use (ADR-0033
 * amendment 2), so the stored rows can be compared with what the signed files say.
 */
record PackRows(
    Version version,
    List<Artefact> artefacts,
    List<Requirement> requirements,
    List<Procedure> procedures,
    List<Rule> rules) {

  /** The version row's derived columns; JSON values in canonical form. */
  record Version(
      String packId,
      String packVersion,
      String standardId,
      String name,
      String standardVersion,
      String platformApi,
      String rulesRuntime,
      String manifest) {}

  record Artefact(String path, String kind, String content) {}

  record Requirement(
      String requirementId,
      String parentId,
      int level,
      String shortTitle,
      boolean critical,
      boolean assessable,
      int ordinal) {}

  record Procedure(String procedureId, String requirementId, List<String> procedureTypes) {}

  record Rule(
      String ruleId,
      String ruleVersion,
      String ruleType,
      List<String> requirementIds,
      String rulesRuntime,
      String definition) {}

  static PackRows derive(PackContent pack) {
    JsonNode manifest = pack.manifest();
    String packId = pack.packId();
    Version version =
        new Version(
            packId,
            pack.packVersion(),
            manifest.path("standard").path("standardId").asString(""),
            manifest
                .path("displayName")
                .path("en")
                .asString(manifest.path("standard").path("name").asString(packId)),
            manifest.path("standard").path("version").asString(""),
            manifest.path("compatibility").path("platformApi").asString(""),
            manifest.path("compatibility").path("rulesRuntime").asString(""),
            CanonicalJson.canonicalize(manifest));
    Map<String, String> kinds = PackValidator.kindsOf(manifest);
    List<Artefact> artefacts = new ArrayList<>();
    for (Map.Entry<String, JsonNode> file : pack.files().entrySet()) {
      artefacts.add(
          new Artefact(
              file.getKey(),
              kinds.getOrDefault(file.getKey(), "pack-manifest"),
              CanonicalJson.canonicalize(file.getValue())));
    }
    List<Requirement> requirements = new ArrayList<>();
    List<Procedure> procedures = new ArrayList<>();
    List<Rule> rules = new ArrayList<>();
    for (Map.Entry<String, String> e : kinds.entrySet()) {
      JsonNode doc = pack.files().get(e.getKey());
      if (doc == null) {
        continue;
      }
      if ("requirement-catalogue".equals(e.getValue())) {
        int ordinal = 0;
        for (JsonNode r : doc.path("requirements")) {
          String id = r.path("requirementId").asString("");
          requirements.add(
              new Requirement(
                  id,
                  r.has("parentId") ? r.path("parentId").asString("") : null,
                  r.path("level").asInt(1),
                  r.path("shortTitle").asString(""),
                  r.path("critical").asBoolean(false),
                  r.path("assessable").asBoolean(true),
                  ordinal++));
          for (JsonNode p : r.path("testingProcedures")) {
            List<String> types = new ArrayList<>();
            p.path("procedureTypes").forEach(t -> types.add(t.asString("")));
            procedures.add(new Procedure(p.path("procedureId").asString(""), id, types));
          }
        }
      } else if ("rule".equals(e.getValue())) {
        List<String> reqs = new ArrayList<>();
        doc.path("requirementIds").forEach(r -> reqs.add(r.asString("")));
        rules.add(
            new Rule(
                doc.path("ruleId").asString(""),
                doc.path("ruleVersion").asString(""),
                doc.path("ruleType").asString(""),
                reqs,
                doc.path("rulesRuntime").asString(""),
                CanonicalJson.canonicalize(doc)));
      }
    }
    return new PackRows(version, artefacts, requirements, procedures, rules);
  }
}
