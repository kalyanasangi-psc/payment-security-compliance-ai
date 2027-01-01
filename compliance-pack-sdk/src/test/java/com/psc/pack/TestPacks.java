package com.psc.pack;

import com.psc.pack.json.Json;
import com.psc.pack.source.SourceRegister;
import com.psc.pack.validate.PackContent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Loads the synthetic packs and makes modified in-memory copies for negative tests. */
public final class TestPacks {

  public static final Path ROOT = Path.of(System.getProperty("psc.repo.root"));

  private TestPacks() {}

  public static PackContent load(String pack) throws IOException {
    return PackContent.fromDirectory(ROOT.resolve("compliance-packs").resolve(pack));
  }

  /** Writes the invented standard with 300 requirements into {@code folder}. */
  public static PackContent large(Path folder) throws IOException, InterruptedException {
    Process generator =
        new ProcessBuilder(
                "python3",
                "-I",
                ROOT.resolve("compliance-packs/large-sample/generate.py").toString(),
                folder.toString())
            .inheritIO()
            .start();
    if (generator.waitFor() != 0) {
      throw new IOException("the large sample pack was not written");
    }
    return PackContent.fromDirectory(folder);
  }

  public static SourceRegister register() throws IOException {
    return SourceRegister.load(ROOT.resolve("compliance-packs/source-register.json"));
  }

  /** Copy of {@code pack} with one file replaced by {@code change(copy of file)}. */
  public static PackContent edit(PackContent pack, String file, UnaryOperator<ObjectNode> change) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.put(file, change.apply((ObjectNode) pack.files().get(file).deepCopy()));
    return new PackContent(files);
  }

  public static PackContent with(PackContent pack, String file, String json) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.put(file, Json.parse(json));
    return new PackContent(files);
  }
}
