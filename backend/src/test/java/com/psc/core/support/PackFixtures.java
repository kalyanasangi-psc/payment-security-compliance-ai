package com.psc.core.support;

import com.psc.core.packregistry.internal.PackOperator;
import com.psc.pack.bundle.Bundle;
import com.psc.pack.bundle.PackSignatures;
import com.psc.pack.crypto.P256;
import com.psc.pack.json.Json;
import com.psc.pack.validate.PackContent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Builds, signs and stages synthetic pack bundles; drives the operator as psc_pack_admin. */
public final class PackFixtures {

  public static final Path REPO = Path.of("..").toAbsolutePath().normalize();
  public static final String PACK_ADMIN_PASSWORD = "psc_pack_admin_local_only";
  public static final String KEY_ID = "test-signing-1";

  private final Path artifacts;

  /**
   * One signing key for the whole test JVM: Core re-verifies installed packs against the configured
   * trust store before use (ADR-0033 amendment 2), which {@link IntegrationTest} writes with it.
   */
  public static final KeyPair SHARED_KEY = P256.generate();

  private final KeyPair trusted = SHARED_KEY;

  public PackFixtures(Path artifacts) {
    this.artifacts = artifacts;
  }

  public PackOperator operator() {
    return new PackOperator(
        () ->
            DriverManager.getConnection(
                Containers.jdbcUrl(), "psc_pack_admin", PACK_ADMIN_PASSWORD),
        artifacts,
        PackSignatures.verifier(Map.of(KEY_ID, trusted.getPublic())));
  }

  public KeyPair trustedKey() {
    return trusted;
  }

  public static PackContent load(String pack) {
    try {
      return PackContent.fromDirectory(REPO.resolve("compliance-packs").resolve(pack));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * The invented standard with 300 requirements, for tests of size. It is not in the repository:
   * {@code compliance-packs/large-sample/generate.py} writes the same bytes in every run.
   */
  public static PackContent large() {
    try {
      Path folder = Files.createTempDirectory("psc-large-pack");
      Process generator =
          new ProcessBuilder(
                  "python3",
                  "-I",
                  REPO.resolve("compliance-packs/large-sample/generate.py").toString(),
                  folder.toString())
              .inheritIO()
              .start();
      if (generator.waitFor() != 0) {
        throw new IllegalStateException("the large sample pack was not written");
      }
      PackContent pack = PackContent.fromDirectory(folder);
      org.springframework.util.FileSystemUtils.deleteRecursively(folder);
      return pack;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  public static PackContent edit(PackContent pack, String file, UnaryOperator<ObjectNode> change) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.put(file, change.apply((ObjectNode) pack.files().get(file).deepCopy()));
    return new PackContent(files);
  }

  /**
   * SDS-1 without its second chapter, whose critical requirements need a connected system. Most
   * tests are about the first one and complete an assessment without that.
   */
  public static PackContent firstChapter(PackContent pack) {
    return withoutTests(firstChapterWithTests(pack));
  }

  /** The pack asks for no security test. */
  private static PackContent withoutTests(PackContent pack) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.remove("test-definitions.json");
    return edit(
        new PackContent(files),
        "manifest.json",
        manifest -> {
          ((ObjectNode) manifest.path("contents")).remove("testDefinitions");
          return manifest;
        });
  }

  /**
   * The first chapter, whose requirement SDS-1.1 needs a test that the platform's own tool can run
   * (with an attacking profile next to the harmless one), and SDS-1.2 one that attacks.
   */
  public static PackContent testable(PackContent pack) {
    return edit(
        firstChapterWithTests(pack),
        "test-definitions.json",
        file -> {
          var tests = (tools.jackson.databind.node.ArrayNode) file.path("tests");
          ObjectNode tls = (ObjectNode) tests.get(0);
          ((tools.jackson.databind.node.ArrayNode) tls.path("approvedProfiles"))
              .addObject()
              .put("profileId", "tls-hard")
              .put("intrusive", true)
              .put("maxRatePerSecond", 5);
          ObjectNode attack = tls.deepCopy();
          attack.put("testId", "SDS-T-ATTACK");
          attack.put("safetyClass", "intrusive");
          ((tools.jackson.databind.node.ArrayNode) attack.path("approvalRequirements"))
              .add("platform_testing_operations");
          ((tools.jackson.databind.node.ArrayNode) attack.path("applicableRequirements"))
              .removeAll()
              .add("SDS-1.2");
          tests.add(attack);
          return file;
        });
  }

  private static PackContent firstChapterWithTests(PackContent pack) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.keySet().removeIf(path -> path.matches("rules/[a-z]+-2\\.\\d\\.json"));
    PackContent first =
        edit(new PackContent(files), "catalogue.json", c -> without(c, "requirements"));
    first = edit(first, "evidence-definitions.json", d -> without(d, "definitions"));
    first = edit(first, "test-definitions.json", t -> without(t, "tests"));
    first =
        edit(
            first,
            "discovery.json",
            d -> {
              removeIf(
                  d.path("questions"),
                  q -> q.toString().matches(".*(changes_software|public_website).*"));
              return d;
            });
    first = edit(first, "ui.json", u -> without(u, "requirementGrouping"));
    return edit(
        first,
        "manifest.json",
        m -> {
          removeIf(
              m.path("contents").path("rules"), r -> r.asString().matches(".*-2\\.\\d\\.json"));
          return m;
        });
  }

  private static ObjectNode without(ObjectNode file, String list) {
    removeIf(file.path(list), entry -> entry.toString().contains("\"SDS-2"));
    return file;
  }

  private static void removeIf(JsonNode list, java.util.function.Predicate<JsonNode> test) {
    for (int i = list.size() - 1; i >= 0; i--) {
      if (test.test(list.get(i))) {
        ((tools.jackson.databind.node.ArrayNode) list).remove(i);
      }
    }
  }

  /** A copy of {@code pack} without its guidance documents. */
  public static PackContent withoutKnowledge(PackContent pack) {
    Map<String, JsonNode> files = new HashMap<>(pack.files());
    files.keySet().removeIf(path -> path.startsWith("knowledge/"));
    return edit(
        new PackContent(files),
        "manifest.json",
        manifest -> {
          ((ObjectNode) manifest.path("contents")).remove("knowledgeDocuments");
          return manifest;
        });
  }

  /** A copy of {@code pack} with every packVersion field set to {@code version}. */
  public static PackContent withVersion(PackContent pack, String version) {
    Map<String, JsonNode> files = new HashMap<>();
    pack.files()
        .forEach((path, doc) -> {
          ObjectNode copy = (ObjectNode) doc.deepCopy();
          if (copy.has("packVersion")) {
            copy.put("packVersion", version);
          }
          files.put(path, copy);
        });
    return new PackContent(files);
  }

  /** Writes the bundle and a signature by {@code key}; returns the bundle SHA-256. */
  public String stage(PackContent pack, KeyPair key) {
    byte[] bytes = Bundle.build(pack);
    return stageBytes(pack.packId(), pack.packVersion(), bytes, key);
  }

  public String stage(PackContent pack) {
    return stage(pack, trusted);
  }

  public String stageBytes(String packId, String version, byte[] bytes, KeyPair key) {
    try {
      Files.createDirectories(artifacts);
      Path file = artifacts.resolve(Bundle.fileName(packId, version));
      Files.write(file, bytes);
      String digest = Bundle.sha256Hex(bytes);
      Files.writeString(
          Path.of(file + ".sig"),
          PackSignatures.signer(KEY_ID, key.getPrivate()).sign(digest).toJson(),
          StandardCharsets.UTF_8);
      return digest;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A copy of a synthetic pack whose packId (in every file) is {@code <pack>-<suffix>}. */
  public static PackContent unique(String pack, String suffix) {
    return renamed(load(pack), pack + "-" + suffix);
  }

  public static PackContent renamed(PackContent pack, String id) {
    Map<String, JsonNode> files = new HashMap<>();
    pack.files()
        .forEach((path, doc) -> {
          ObjectNode copy = (ObjectNode) doc.deepCopy();
          if (copy.has("packId")) {
            copy.put("packId", id);
          }
          files.put(path, copy);
        });
    return new PackContent(files);
  }

  public static JsonNode json(String text) {
    return Json.parse(text);
  }
}
