package com.psc.core.evidence.internal.provenance;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.internal.persistence.ProvenanceFactsReader.Facts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The provenance check's rules, and its required-field list pinned to the evidence schema. */
class ProvenanceCheckTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String HASH = "a".repeat(64);
  private static final String ORIGINAL = "b".repeat(64);
  private static final UUID UPLOAD = UUID.randomUUID();
  private static final UUID EVIDENCE = UUID.randomUUID();
  private static final UUID PRINCIPAL = UUID.randomUUID();

  @Test
  void theRequiredFieldsMatchTheEvidenceRecordSchema() throws Exception {
    JsonNode schema =
        JSON.readTree(
            Files.readString(
                Path.of(
                    "..",
                    "documentation",
                    "architecture",
                    "schemas",
                    "evidence-record.schema.json")));
    List<String> required = new ArrayList<>();
    schema.path("required").forEach(n -> required.add(n.asString()));
    List<String> covered = new ArrayList<>(ProvenanceCheck.STORED_REQUIRED);
    covered.addAll(ProvenanceCheck.DERIVED_REQUIRED);
    assertThat(covered).containsExactlyInAnyOrderElementsOf(required);
  }

  private static ObjectNode provenance() {
    ObjectNode p = JSON.createObjectNode();
    p.put("sourceSystem", "manual_upload");
    p.put("collectionMethod", "manual_upload");
    ObjectNode collector = p.putObject("collector");
    collector.put("identity", "psc-core-upload");
    collector.put("version", "1");
    collector.put("principalId", PRINCIPAL.toString());
    p.put("collectedAt", "2026-12-21T10:00:00Z");
    p.put("integrityHash", HASH);
    p.put("classification", "confidential");
    p.put("trustLevel", "T2_manual_upload");
    ObjectNode pipeline = p.putObject("pipeline");
    pipeline.put("malwareScan", "clean");
    pipeline.put("scannerVersion", "clamav-1");
    pipeline.put("parserVersion", "parser-1");
    pipeline.put("uploadId", UPLOAD.toString());
    pipeline.put("originalSha256", ORIGINAL);
    pipeline.put("intermediateSha256", "c".repeat(64));
    ObjectNode dlp = pipeline.putObject("dlp");
    dlp.put("recogniserVersion", "dlp-1");
    dlp.put("outcome", "clean");
    ObjectNode t = p.putArray("transformations").addObject();
    t.put("step", "parse");
    t.put("tool", "parser");
    t.put("version", "1.0.0");
    t.put("at", "2026-12-21T10:00:00Z");
    return p;
  }

  private static Facts facts(UnaryOperator<ObjectNode> change, long mappings, String stage) {
    return new Facts(
        UUID.randomUUID(),
        UUID.randomUUID(),
        EVIDENCE,
        1,
        HASH,
        "confidential",
        "T2_manual_upload",
        "manual_upload",
        PRINCIPAL,
        change.apply(provenance()).toString(),
        UPLOAD,
        true,
        stage,
        EVIDENCE,
        ORIGINAL,
        "clamav-1",
        "parser-1",
        "dlp-1",
        mappings);
  }

  @Test
  void aCompleteVersionPasses() {
    assertThat(ProvenanceCheck.failures(facts(p -> p, 1, "accepted"))).isEmpty();
  }

  @Test
  void eachGapIsNamedWithoutValues() {
    assertThat(ProvenanceCheck.failures(facts(p -> p, 0, "accepted")))
        .containsExactly("no_mapping");
    assertThat(ProvenanceCheck.failures(facts(p -> p.without("integrityHash"), 1, "accepted")))
        .containsExactly("missing_field:integrityHash");
    assertThat(
            ProvenanceCheck.failures(
                facts(p -> p.put("integrityHash", "d".repeat(64)), 1, "accepted")))
        .containsExactly("hash_mismatch");
    assertThat(
            ProvenanceCheck.failures(
                facts(p -> p.put("trustLevel", "T7_laboratory_report"), 1, "accepted")))
        .containsExactly("column_mismatch:trustLevel");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      p.putArray("transformations");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("no_transformations");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("transformations").get(0)).remove("tool");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("transformation_incomplete");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("collector")).remove("version");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("collector_incomplete");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("pipeline")).put("originalSha256", "e".repeat(64));
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("pipeline_mismatch:originalSha256");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("pipeline").path("dlp")).remove("recogniserVersion");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("pipeline_missing:dlp.recogniserVersion");
    assertThat(ProvenanceCheck.failures(facts(p -> p, 1, "parsed")))
        .containsExactly("pipeline_mismatch:upload");
  }

  /** Review of V24, finding 5: wrong types, values and dates are not complete provenance. */
  @Test
  void malformedAndInvalidValuesAreReported() {
    assertThat(
            ProvenanceCheck.failures(
                facts(p -> p.put("pipeline", "malformed:string"), 1, "accepted")))
        .containsExactly("malformed:pipeline");
    assertThat(
            ProvenanceCheck.failures(
                facts(p -> p.put("transformations", "malformed:object"), 1, "accepted")))
        .containsExactly("malformed:transformations");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("pipeline").path("dlp")).put("outcome", "rejected");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("pipeline_invalid:dlp.outcome");
    assertThat(
            ProvenanceCheck.failures(facts(p -> p.put("collectedAt", "yesterday"), 1, "accepted")))
        .containsExactly("invalid_date:collectedAt");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("transformations").get(0)).put("at", "soon");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("transformation_incomplete");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("collector"))
                          .put("principalId", UUID.randomUUID().toString());
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("collector_mismatch:principalId");
    assertThat(
            ProvenanceCheck.failures(
                facts(
                    p -> {
                      ((ObjectNode) p.path("collector")).remove("principalId");
                      return p;
                    },
                    1,
                    "accepted")))
        .containsExactly("collector_mismatch:principalId");
  }

  @Test
  void unreadableProvenanceIsReported() {
    Facts f = facts(p -> p, 1, "accepted");
    Facts broken =
        new Facts(
            f.versionId(),
            f.tenantId(),
            f.evidenceId(),
            1,
            f.integritySha256(),
            f.classification(),
            f.trustLevel(),
            f.collectionMethod(),
            f.collectedBy(),
            "not json",
            f.uploadId(),
            true,
            "accepted",
            f.uploadEvidenceId(),
            f.uploadReceivedSha256(),
            f.uploadScannerVersion(),
            f.uploadParserVersion(),
            f.uploadDlpRulesetVersion(),
            1);
    assertThat(ProvenanceCheck.failures(broken)).containsExactly("provenance_unreadable");
  }
}
