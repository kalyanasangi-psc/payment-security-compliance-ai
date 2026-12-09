package com.psc.core.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Error;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.File;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** Validates JSON against component and response schemas in {@code openapi-core.yaml}. */
public final class OpenApiSchemas {

  public static final File SPEC = new File("../documentation/architecture/api/openapi-core.yaml");
  private static final JsonNode ROOT = new YAMLMapper().readTree(SPEC);

  /** Base the spec is validated from, so {@code ../schemas/x.schema.json} refs resolve locally. */
  private static final String SPEC_ID = "https://psc.test/api/openapi-core.json";

  private static final SchemaRegistry REGISTRY =
      SchemaRegistry.withDefaultDialect(
          SpecificationVersion.DRAFT_2020_12,
          builder ->
              builder
                  .schemas(localSchemas())
                  .schemaLoader(loader -> loader.fetchRemoteResources(false)));

  /**
   * The JSON schemas next to the API contract, under the URI the contract's relative refs resolve
   * to and under their own {@code $id} base (for refs between schemas). No network access.
   */
  private static Map<String, String> localSchemas() {
    Map<String, String> texts = new java.util.HashMap<>();
    File[] files =
        new File("../documentation/architecture/schemas")
            .listFiles(f -> f.getName().endsWith(".schema.json"));
    for (File file : java.util.Objects.requireNonNull(files)) {
      try {
        String text = java.nio.file.Files.readString(file.toPath());
        texts.put("https://psc.test/schemas/" + file.getName(), text);
        texts.put("https://schemas.example.invalid/psc/v1/" + file.getName(), text);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
    return texts;
  }

  private OpenApiSchemas() {}

  public static JsonNode root() {
    return ROOT;
  }

  public static void assertValid(String componentSchema, JsonNode instance) {
    validate("#/components/schemas/" + componentSchema, instance);
  }

  /** Validates against the JSON response schema of an operation. */
  public static void assertValidResponse(String operationId, String status, JsonNode instance) {
    for (Map.Entry<String, JsonNode> path : ROOT.path("paths").properties()) {
      for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
        if (operationId.equals(op.getValue().path("operationId").asString(""))) {
          String pointer =
              "#/paths/"
                  + path.getKey().replace("~", "~0").replace("/", "~1")
                  + "/"
                  + op.getKey()
                  + "/responses/"
                  + status;
          JsonNode response = ROOT.at(pointer.substring(1));
          if (response.has("$ref")) {
            pointer = response.get("$ref").asString();
          }
          validate(pointer + "/content/application~1json/schema", instance);
          return;
        }
      }
    }
    throw new AssertionError("no operation " + operationId);
  }

  private static void validate(String pointer, JsonNode instance) {
    ObjectNode schema = (ObjectNode) ROOT.deepCopy();
    schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
    schema.put("$id", SPEC_ID);
    schema.put("$ref", pointer);
    List<Error> errors = REGISTRY.getSchema(schema).validate(instance);
    assertThat(errors).as("%s against %s", instance, pointer).isEmpty();
  }
}
