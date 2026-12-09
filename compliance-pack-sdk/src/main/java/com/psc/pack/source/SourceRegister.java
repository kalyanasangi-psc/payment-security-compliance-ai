package com.psc.pack.source;

import com.psc.pack.json.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * Machine-readable standards dependency register (ADR-0033 §7). Packs may be authored and installed
 * only when their register entry is {@code available} (FR-PACK-09).
 */
public final class SourceRegister {

  /** A register entry. */
  public record Entry(String registerEntryId, String standardId, String status) {}

  private final Map<String, Entry> entries;

  public SourceRegister(Map<String, Entry> entries) {
    this.entries = Map.copyOf(entries);
  }

  public static SourceRegister load(Path file) throws IOException {
    return fromJson(Json.parse(Files.readAllBytes(file)));
  }

  public static SourceRegister fromJson(JsonNode root) {
    Map<String, Entry> map = new HashMap<>();
    for (JsonNode e : root.path("entries")) {
      Entry entry =
          new Entry(
              e.path("registerEntryId").asString(""),
              e.path("standardId").asString(""),
              e.path("status").asString(""));
      if (map.put(entry.registerEntryId(), entry) != null) {
        throw new IllegalArgumentException("duplicate register entry " + entry.registerEntryId());
      }
    }
    return new SourceRegister(map);
  }

  public Optional<Entry> entry(String registerEntryId) {
    return Optional.ofNullable(entries.get(registerEntryId));
  }
}
