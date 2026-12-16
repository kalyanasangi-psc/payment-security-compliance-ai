package com.psc.core.audit.internal.restore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Local and test evidence (amendment 2 point 18): a JSON file with {@code restorePoint}, {@code
 * restoreEventTime}, {@code targetCluster}, {@code reference}, {@code incident} and {@code
 * summary}. Nothing in it is verified.
 */
public final class LocalRestoreEvidence implements RestoreEvidence {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Path file;

  public LocalRestoreEvidence(Path file) {
    this.file = file;
  }

  @Override
  public Evidence collect() throws IOException {
    try {
      byte[] bytes = Files.readAllBytes(file);
      JsonNode doc = JSON.readTree(bytes);
      return new Evidence(
          Instant.parse(doc.required("restorePoint").asString()),
          Instant.parse(doc.required("restoreEventTime").asString()),
          doc.required("targetCluster").asString(),
          doc.path("reference").asString("local"),
          doc.path("incident").asString(""),
          doc.path("summary").asString(""),
          AuditRestore.sha256Hex(bytes),
          false);
    } catch (JacksonException | DateTimeParseException e) {
      throw new IOException("invalid restore evidence file", e);
    }
  }
}
