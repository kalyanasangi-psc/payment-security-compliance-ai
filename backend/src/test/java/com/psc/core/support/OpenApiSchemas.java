package com.psc.core.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Validates JSON against component and response schemas in {@code openapi-core.yaml}. */
public final class OpenApiSchemas {

  public static final File SPEC = new File("../documentation/architecture/api/openapi-core.yaml");
  private static final JsonNode ROOT = load();
  private static final JsonSchemaFactory FACTORY =
      JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);

  private OpenApiSchemas() {}

  public static JsonNode root() {
    return ROOT;
  }

  public static void assertValid(String componentSchema, JsonNode instance) {
    validate("#/components/schemas/" + componentSchema, instance);
  }

  /** Validates against the JSON response schema of an operation. */
  public static void assertValidResponse(String operationId, String status, JsonNode instance) {
    for (Iterator<Map.Entry<String, JsonNode>> paths = ROOT.path("paths").properties().iterator();
        paths.hasNext(); ) {
      Map.Entry<String, JsonNode> path = paths.next();
      for (Iterator<Map.Entry<String, JsonNode>> ops = path.getValue().properties().iterator();
          ops.hasNext(); ) {
        Map.Entry<String, JsonNode> op = ops.next();
        if (operationId.equals(op.getValue().path("operationId").asText())) {
          String pointer =
              "#/paths/"
                  + path.getKey().replace("~", "~0").replace("/", "~1")
                  + "/"
                  + op.getKey()
                  + "/responses/"
                  + status;
          JsonNode response = at(pointer);
          if (response.has("$ref")) {
            pointer = response.get("$ref").asText();
          }
          validate(pointer + "/content/application~1json/schema", instance);
          return;
        }
      }
    }
    throw new AssertionError("no operation " + operationId);
  }

  private static void validate(String pointer, JsonNode instance) {
    ObjectNode schema = ROOT.deepCopy();
    schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
    schema.put("$ref", pointer);
    Set<ValidationMessage> errors = FACTORY.getSchema(schema).validate(instance);
    assertThat(errors).as("%s against %s", instance, pointer).isEmpty();
  }

  private static JsonNode at(String pointer) {
    return ROOT.at(pointer.substring(1));
  }

  private static JsonNode load() {
    try {
      return new ObjectMapper(new YAMLFactory()).readTree(SPEC);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
