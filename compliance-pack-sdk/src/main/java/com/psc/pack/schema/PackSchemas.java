package com.psc.pack.schema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.psc.pack.model.Issue;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * JSON Schema 2020-12 validation against the platform schemas bundled from {@code
 * documentation/architecture/schemas}. Schemas resolve only from the bundled set; remote fetching
 * is disabled.
 */
public final class PackSchemas {

  public static final String BASE = "https://schemas.example.invalid/psc/v1/";
  private static final String[] NAMES = {
    "common",
    "assessment",
    "pack-manifest",
    "requirement-catalogue",
    "rule",
    "evidence-definition",
    "security-test-definition",
    "status-mapping",
    "report-template",
    "discovery",
    "knowledge-document",
    "ui-configuration",
    "workflow-extension",
    "control-library",
    "customer-architecture",
    "evidence-record",
    "common-event"
  };

  private final SchemaRegistry registry;
  private final Map<String, Schema> cache = new HashMap<>();

  public PackSchemas() {
    Map<String, String> texts = new HashMap<>();
    for (String name : NAMES) {
      texts.put(BASE + name + ".schema.json", read(name));
    }
    this.registry =
        SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder ->
                builder.schemas(texts).schemaLoader(loader -> loader.fetchRemoteResources(false)));
  }

  /** Validates {@code document} against {@code <schemaName>.schema.json}. */
  public synchronized List<Issue> validate(String schemaName, String file, JsonNode document) {
    Schema schema =
        cache.computeIfAbsent(
            schemaName, n -> registry.getSchema(SchemaLocation.of(BASE + n + ".schema.json")));
    List<Issue> issues = new ArrayList<>();
    for (Error error : schema.validate(document)) {
      issues.add(
          new Issue("SCHEMA", file, error.getInstanceLocation().toString(), error.getMessage()));
    }
    return issues;
  }

  private static String read(String name) {
    String resource = "/com/psc/pack/schemas/" + name + ".schema.json";
    try (InputStream in = PackSchemas.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("schema missing from SDK resources: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
