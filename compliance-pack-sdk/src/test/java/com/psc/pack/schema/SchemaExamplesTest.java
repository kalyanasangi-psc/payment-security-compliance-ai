package com.psc.pack.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.pack.TestPacks;
import com.psc.pack.json.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Every schema example in documentation/architecture/schemas/examples behaves as indexed. */
class SchemaExamplesTest {

  @Test
  void validExamplesPassAndInvalidExamplesFail() throws Exception {
    Path dir = TestPacks.ROOT.resolve("documentation/architecture/schemas/examples");
    PackSchemas schemas = new PackSchemas();
    int checked = 0;
    for (JsonNode entry : Json.parse(Files.readAllBytes(dir.resolve("index.json")))) {
      String file = entry.path("file").asString();
      String schema = entry.path("schema").asString().replace(".schema.json", "");
      var issues =
          schemas.validate(schema, file, Json.parse(Files.readAllBytes(dir.resolve(file))));
      if ("valid".equals(entry.path("expect").asString())) {
        assertThat(issues).as(file).isEmpty();
      } else {
        assertThat(issues).as(file).isNotEmpty();
      }
      checked++;
    }
    assertThat(checked).isEqualTo(19);
  }
}
