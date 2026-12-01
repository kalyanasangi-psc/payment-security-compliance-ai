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
  private static final SchemaRegistry REGISTRY =
      SchemaRegistry.withDefaultDialect(
          SpecificationVersion.DRAFT_2020_12,
          builder -> builder.schemaLoader(loader -> loader.fetchRemoteResources(false)));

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
    schema.put("$ref", pointer);
    List<Error> errors = REGISTRY.getSchema(schema).validate(instance);
    assertThat(errors).as("%s against %s", instance, pointer).isEmpty();
  }
}
