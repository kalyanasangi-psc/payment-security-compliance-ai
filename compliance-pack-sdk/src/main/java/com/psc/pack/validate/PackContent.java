package com.psc.pack.validate;

import com.psc.pack.json.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/**
 * The files of a pack, keyed by pack-relative path with forward slashes. Loaded from an authoring
 * directory or from a bundle; only {@code .json} files are pack content.
 */
public record PackContent(Map<String, JsonNode> files) {

  public static final String MANIFEST = "manifest.json";
  private static final int MAX_FILES = 2000;
  private static final long MAX_FILE_BYTES = 5L * 1024 * 1024;

  public PackContent {
    files = Map.copyOf(new TreeMap<>(files));
  }

  /** Loads every {@code .json} file under {@code dir}; other files are rejected as unexpected. */
  public static PackContent fromDirectory(Path dir) throws IOException {
    Map<String, JsonNode> files = new TreeMap<>();
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(dir)) {
      paths =
          walk.filter(p -> !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
              .sorted()
              .toList();
    }
    if (paths.size() > MAX_FILES) {
      throw new IOException("too many files in pack");
    }
    for (Path path : paths) {
      String rel = dir.relativize(path).toString().replace('\\', '/');
      if (rel.startsWith(".") || rel.contains("/.")) {
        continue;
      }
      if (Files.isSymbolicLink(path)
          || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("symbolic links and special files are not allowed in packs: " + rel);
      }
      if (!rel.endsWith(".json")) {
        throw new IOException("unexpected non-JSON file in pack: " + rel);
      }
      if (Files.size(path) > MAX_FILE_BYTES) {
        throw new IOException("file too large: " + rel);
      }
      files.put(rel, Json.parse(strictUtf8(Files.readAllBytes(path), rel)));
    }
    return new PackContent(files);
  }

  private static String strictUtf8(byte[] bytes, String rel) throws IOException {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes))
          .toString();
    } catch (java.nio.charset.CharacterCodingException e) {
      throw new IOException("invalid UTF-8 in " + rel, e);
    }
  }

  public JsonNode manifest() {
    JsonNode manifest = files.get(MANIFEST);
    return manifest == null ? Json.MAPPER.createObjectNode() : manifest;
  }

  public String packId() {
    return manifest().path("packId").asString("");
  }

  public String packVersion() {
    return manifest().path("packVersion").asString("");
  }
}
