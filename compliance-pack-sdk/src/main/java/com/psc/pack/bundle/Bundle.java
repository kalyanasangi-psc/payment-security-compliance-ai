package com.psc.pack.bundle;

import com.psc.pack.json.CanonicalJson;
import com.psc.pack.json.Json;
import com.psc.pack.validate.PackContent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Canonical pack bundle (ADR-0033 §2): canonical JSON of {@code {"format", "files"}}. Reading a
 * bundle requires its bytes to be exactly canonical, so one bundle has exactly one digest.
 */
public final class Bundle {

  public static final String FORMAT = "psc-pack-bundle/1";
  public static final String EXTENSION = ".pscpack";
  public static final long MAX_BYTES = 50L * 1024 * 1024;

  private Bundle() {}

  public static byte[] build(PackContent pack) {
    ObjectNode root = Json.MAPPER.createObjectNode();
    root.put("format", FORMAT);
    ObjectNode files = root.putObject("files");
    pack.files().forEach(files::set);
    return CanonicalJson.canonicalize(root).getBytes(StandardCharsets.UTF_8);
  }

  public static String fileName(String packId, String packVersion) {
    return packId + "-" + packVersion + EXTENSION;
  }

  public static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Parses a bundle; rejects unknown formats and bytes that are not in canonical form. */
  public static PackContent read(byte[] bytes) {
    if (bytes.length > MAX_BYTES) {
      throw new IllegalArgumentException("bundle too large");
    }
    JsonNode root = Json.parse(bytes);
    if (!FORMAT.equals(root.path("format").asString(""))
        || !root.path("files").isObject()
        || root.size() != 2) {
      throw new IllegalArgumentException("not a " + FORMAT + " bundle");
    }
    byte[] canonical = CanonicalJson.canonicalize(root).getBytes(StandardCharsets.UTF_8);
    if (!MessageDigest.isEqual(canonical, bytes)) {
      throw new IllegalArgumentException("bundle is not in canonical form");
    }
    Map<String, JsonNode> files = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> e : root.path("files").properties()) {
      files.put(e.getKey(), e.getValue());
    }
    return new PackContent(files);
  }
}
