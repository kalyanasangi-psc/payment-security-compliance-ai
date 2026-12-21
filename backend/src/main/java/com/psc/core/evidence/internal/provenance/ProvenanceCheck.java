package com.psc.core.evidence.internal.provenance;

import com.psc.core.evidence.internal.persistence.ProvenanceFactsReader.Facts;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Release gate 7 (first half): whether one evidence version carries its mandatory provenance
 * (FR-PROV-01/03). Returns low-cardinality failure codes, never values. "Mandatory" is the {@code
 * required} list of {@code evidence-record.schema.json} (pinned by a test) plus the pipeline facts
 * Core records for an upload, checked against the version's columns and its upload's columns. A
 * field of the wrong JSON type arrives as the marker {@code malformed:<type>} (V24) and is reported
 * as {@code malformed:<field>}.
 */
public final class ProvenanceCheck {

  /** The schema's required fields that Core stores in the provenance column. */
  static final List<String> STORED_REQUIRED =
      List.of(
          "sourceSystem",
          "collectionMethod",
          "collector",
          "collectedAt",
          "integrityHash",
          "classification",
          "trustLevel",
          "pipeline",
          "transformations");

  /** The schema's required fields Core builds when the record is read (from columns). */
  static final List<String> DERIVED_REQUIRED =
      List.of("schemaVersion", "evidenceId", "evidenceVersion", "tenantId", "mappings");

  private static final Pattern SHA256 = Pattern.compile("^[a-f0-9]{64}$");
  private static final Set<String> STEPS =
      Set.of("parse", "ocr", "redact", "normalize", "chunk", "embed");

  /** DLP outcomes of an accepted version; a rejected outcome is never evidence. */
  private static final Set<String> ACCEPTED_DLP = Set.of("clean", "redacted");

  private static final String MALFORMED = "malformed:";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ProvenanceCheck() {}

  /** The failed checks of one version; empty when its provenance is complete. */
  public static List<String> failures(Facts f) {
    List<String> out = new ArrayList<>();
    if (f.evidenceId() == null || f.tenantId() == null || f.versionNo() < 1) {
      out.add("missing_field:identifiers");
    }
    if (f.mappings() < 1) {
      out.add("no_mapping");
    }
    JsonNode p;
    try {
      p = f.provenanceJson() == null ? null : JSON.readTree(f.provenanceJson());
    } catch (tools.jackson.core.JacksonException e) {
      p = null;
    }
    if (p == null || !p.isObject()) {
      out.add("provenance_unreadable");
      return out;
    }
    for (String field : STORED_REQUIRED) {
      if (!present(p.path(field))) {
        out.add("missing_field:" + field);
      }
    }
    malformed(out, p, "");
    if (present(p.path("collectedAt")) && !dateTime(p.path("collectedAt"))) {
      out.add("invalid_date:collectedAt");
    }
    JsonNode collector = p.path("collector");
    if (collector.isObject()) {
      // The uploader is recorded in both places, or neither (review of V24, N7).
      boolean recorded = present(collector.path("principalId"));
      if (recorded != (f.collectedBy() != null)
          || (recorded
              && !collector.path("principalId").asString().equals(f.collectedBy().toString()))) {
        out.add("collector_mismatch:principalId");
      }
    }
    if (collector.isObject()
        && (!present(collector.path("identity")) || !present(collector.path("version")))) {
      out.add("collector_incomplete");
    }
    if (present(p.path("integrityHash"))
        && !p.path("integrityHash").asString().equals(f.integritySha256())) {
      out.add("hash_mismatch");
    }
    mismatch(out, p, "classification", f.classification());
    mismatch(out, p, "trustLevel", f.trustLevel());
    mismatch(out, p, "collectionMethod", f.collectionMethod());
    pipeline(out, p.path("pipeline"), f);
    transformations(out, p.path("transformations"));
    return out;
  }

  private static void pipeline(List<String> out, JsonNode pipeline, Facts f) {
    if (!pipeline.isObject()) {
      return; // reported as missing_field:pipeline
    }
    if (!"clean".equals(pipeline.path("malwareScan").asString(""))) {
      out.add("pipeline_missing:malwareScan");
    }
    JsonNode dlp = pipeline.path("dlp");
    if (!present(dlp.path("recogniserVersion"))) {
      out.add("pipeline_missing:dlp.recogniserVersion");
    }
    if (!present(dlp.path("outcome"))) {
      out.add("pipeline_missing:dlp.outcome");
    } else if (!ACCEPTED_DLP.contains(dlp.path("outcome").asString())) {
      out.add("pipeline_invalid:dlp.outcome");
    }
    for (String field : List.of("scannerVersion", "parserVersion", "uploadId", "originalSha256")) {
      if (!present(pipeline.path(field))) {
        out.add("pipeline_missing:" + field);
      }
    }
    if (!SHA256.matcher(pipeline.path("intermediateSha256").asString("")).matches()) {
      out.add("pipeline_missing:intermediateSha256");
    }
    // Against the upload the version came from (ADR-0010 amendment 2).
    if (f.uploadId() == null || f.uploadStage() == null) {
      out.add("pipeline_mismatch:upload");
      return;
    }
    if (!Boolean.TRUE.equals(f.uploadSameTenant())
        || !"accepted".equals(f.uploadStage())
        || !f.evidenceId().equals(f.uploadEvidenceId())) {
      out.add("pipeline_mismatch:upload");
    }
    same(out, pipeline.path("uploadId"), f.uploadId().toString(), "uploadId");
    same(out, pipeline.path("scannerVersion"), f.uploadScannerVersion(), "scannerVersion");
    same(out, pipeline.path("parserVersion"), f.uploadParserVersion(), "parserVersion");
    same(out, dlp.path("recogniserVersion"), f.uploadDlpRulesetVersion(), "dlp.recogniserVersion");
    same(out, pipeline.path("originalSha256"), f.uploadReceivedSha256(), "originalSha256");
  }

  private static void transformations(List<String> out, JsonNode transformations) {
    if (!transformations.isArray()) {
      return; // reported as missing_field:transformations
    }
    if (transformations.isEmpty()) {
      out.add("no_transformations");
      return;
    }
    for (JsonNode t : transformations) {
      if (!STEPS.contains(t.path("step").asString(""))
          || !present(t.path("tool"))
          || !present(t.path("version"))
          || !dateTime(t.path("at"))) {
        out.add("transformation_incomplete");
        return;
      }
    }
  }

  /** Reports every field, at any depth, that arrived as a type marker. */
  private static void malformed(List<String> out, JsonNode node, String prefix) {
    if (node.isObject()) {
      node.properties()
          .forEach(e -> {
            String name = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            if (e.getValue().isString() && e.getValue().asString().startsWith(MALFORMED)) {
              out.add("malformed:" + name);
            } else {
              malformed(out, e.getValue(), name);
            }
          });
    } else if (node.isArray()) {
      for (JsonNode item : node) {
        if (item.isString() && item.asString().startsWith(MALFORMED)) {
          out.add("malformed:" + prefix + "[]");
          return;
        }
        malformed(out, item, prefix + "[]");
      }
    }
  }

  private static boolean dateTime(JsonNode node) {
    if (!node.isString()) {
      return false;
    }
    try {
      java.time.OffsetDateTime.parse(node.asString());
      return true;
    } catch (java.time.format.DateTimeParseException e) {
      return false;
    }
  }

  private static void mismatch(List<String> out, JsonNode p, String field, String column) {
    if (present(p.path(field)) && !p.path(field).asString().equals(column)) {
      out.add("column_mismatch:" + field);
    }
  }

  private static void same(List<String> out, JsonNode value, String expected, String name) {
    if (present(value) && !value.asString().equals(expected)) {
      out.add("pipeline_mismatch:" + name);
    }
  }

  private static boolean present(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return false;
    }
    if (node.isString()) {
      return !node.asString().isBlank();
    }
    return !node.isObject() || !node.isEmpty();
  }
}
