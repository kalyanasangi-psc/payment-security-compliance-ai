package com.psc.pack.cli;

import com.psc.pack.bundle.Bundle;
import com.psc.pack.json.Json;
import com.psc.pack.model.Issue;
import com.psc.pack.model.Report;
import com.psc.pack.rules.RulesRuntime;
import com.psc.pack.schema.PackSchemas;
import com.psc.pack.semver.Semver;
import com.psc.pack.source.SourceRegister;
import com.psc.pack.validate.ControlLibrary;
import com.psc.pack.validate.PackChecks;
import com.psc.pack.validate.PackContent;
import com.psc.pack.validate.PackValidator;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code psc-pack} (COMPLIANCE_PACK_SDK §4). Exit codes: 0 pass, 1 validation failure, 2
 * environment error. Every command prints a JSON report on stdout.
 */
public final class PscPack {

  /** Platform API version this SDK targets (pack {@code compatibility.platformApi}). */
  public static final String PLATFORM_API = "1.1.0";

  static final int PASS = 0;
  static final int FAIL = 1;
  static final int ENVIRONMENT = 2;

  private PscPack() {}

  public static void main(String[] args) {
    System.exit(run(args, System.out));
  }

  /** Runs a command; returns the exit code. */
  public static int run(String[] args, PrintStream out) {
    if (args.length < 2) {
      return usage(out);
    }
    Map<String, String> options = options(args);
    String command = args[0];
    try {
      return switch (command) {
        case "validate", "lint", "test", "compat" -> check(command, Path.of(args[1]), options, out);
        case "bundle" -> bundle(Path.of(args[1]), options, out);
        case "diff" -> diff(Path.of(args[1]), args.length > 2 ? Path.of(args[2]) : null, out);
        case "controls" -> controls(Path.of(args[1]), options, out);
        case "init" -> init(Path.of(args[1]), options, out);
        default -> usage(out);
      };
    } catch (IOException | UncheckedIOException | JacksonException | IllegalArgumentException e) {
      report(
          out,
          command,
          "",
          List.of(Issue.of("ENVIRONMENT", "", String.valueOf(e.getMessage()))),
          "error");
      return ENVIRONMENT;
    }
  }

  private static int check(String command, Path dir, Map<String, String> options, PrintStream out)
      throws IOException {
    PackContent pack = PackContent.fromDirectory(dir);
    Report report = new Report();
    report.addAll(new PackValidator(new PackSchemas()).validate(pack, register(dir, options)));
    RulesRuntime runtime =
        RulesRuntime.forVersion(options.getOrDefault("--rules-runtime", RulesRuntime.CURRENT));
    if (report.passed() && !"validate".equals(command)) {
      report.addAll(PackChecks.lint(pack, runtime));
      if ("test".equals(command) && report.passed()) {
        report.addAll(PackChecks.test(pack, runtime));
      }
      if ("compat".equals(command)) {
        report.addAll(
            compat(pack, options.getOrDefault("--platform-api", PLATFORM_API), runtime.version()));
      }
    }
    return finish(out, command, pack, report);
  }

  /** Static compatibility: platform API and rules runtime ranges (full suite runs in Core, 1.3). */
  public static List<Issue> compat(PackContent pack, String platformApi, String rulesRuntime) {
    List<Issue> issues = new ArrayList<>();
    var c = pack.manifest().path("compatibility");
    if (!Semver.satisfies(platformApi, c.path("platformApi").asString(""))) {
      issues.add(
          Issue.of(
              "COMPAT_PLATFORM_API",
              PackContent.MANIFEST,
              "pack does not support platform API " + platformApi));
    }
    if (!Semver.satisfies(rulesRuntime, c.path("rulesRuntime").asString(""))) {
      issues.add(
          Issue.of(
              "COMPAT_RULES_RUNTIME",
              PackContent.MANIFEST,
              "pack does not support rules runtime " + rulesRuntime));
    }
    if (pack.manifest().path("dependencies").size() > 0) {
      issues.add(
          Issue.of(
              "COMPAT_DEPENDENCIES",
              PackContent.MANIFEST,
              "pack dependencies are not supported yet"));
    }
    return issues;
  }

  private static int bundle(Path dir, Map<String, String> options, PrintStream out)
      throws IOException {
    PackContent pack = PackContent.fromDirectory(dir);
    Report report = new Report();
    report.addAll(new PackValidator(new PackSchemas()).validate(pack, register(dir, options)));
    RulesRuntime runtime = RulesRuntime.forVersion(RulesRuntime.CURRENT);
    if (report.passed()) {
      report.addAll(PackChecks.lint(pack, runtime));
      report.addAll(PackChecks.test(pack, runtime));
    }
    if (!report.passed()) {
      return finish(out, "bundle", pack, report);
    }
    byte[] bytes = Bundle.build(pack);
    Path outDir = Path.of(options.getOrDefault("--out", "build/packs"));
    Files.createDirectories(outDir);
    Path file = outDir.resolve(Bundle.fileName(pack.packId(), pack.packVersion()));
    Files.write(file, bytes);
    ObjectNode node = header("bundle", pack.packId() + "@" + pack.packVersion(), "pass");
    node.put("bundle", file.toString());
    node.put("sha256", Bundle.sha256Hex(bytes));
    out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
    return PASS;
  }

  private static int diff(Path a, Path b, PrintStream out) throws IOException {
    if (b == null) {
      return usage(out);
    }
    PackContent left = Bundle.read(Files.readAllBytes(a));
    PackContent right = Bundle.read(Files.readAllBytes(b));
    ObjectNode node =
        header(
            "diff",
            left.packId() + "@" + left.packVersion() + " -> " + right.packVersion(),
            "pass");
    ArrayNode changes = node.putArray("changes");
    TreeSet<String> paths = new TreeSet<>(left.files().keySet());
    paths.addAll(right.files().keySet());
    for (String path : paths) {
      var l = left.files().get(path);
      var r = right.files().get(path);
      String change = l == null ? "added" : r == null ? "removed" : l.equals(r) ? null : "modified";
      if (change != null) {
        changes.addObject().put("path", path).put("change", change);
      }
    }
    out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
    return PASS;
  }

  /** Checks a common control library against the packs next to it, or in --packs. */
  private static int controls(Path file, Map<String, String> options, PrintStream out)
      throws IOException {
    Path packs =
        options.containsKey("--packs")
            ? Path.of(options.get("--packs"))
            : file.toAbsolutePath().getParent().getParent();
    JsonNode library = Json.parse(Files.readAllBytes(file));
    Map<String, Map<String, Set<String>>> known = new HashMap<>();
    try (Stream<Path> dirs = Files.list(packs)) {
      for (Path dir : dirs.sorted().toList()) {
        if (Files.exists(dir.resolve(PackContent.MANIFEST))) {
          PackContent pack = PackContent.fromDirectory(dir);
          String catalogue = pack.manifest().at("/contents/requirementCatalogue").asString("");
          JsonNode content = pack.files().get(catalogue);
          if (content != null) {
            known
                .computeIfAbsent(pack.packId(), k -> new LinkedHashMap<>())
                .put(pack.packVersion(), ControlLibrary.assessable(content));
          }
        }
      }
    }
    List<Issue> issues =
        ControlLibrary.validate(
            file.getFileName().toString(),
            library,
            new PackSchemas(),
            id -> known.getOrDefault(id, Map.of()));
    String name =
        library.path("libraryId").asString("") + "@" + library.path("libraryVersion").asString("");
    if (!issues.isEmpty()) {
      report(out, "controls", name, issues, "fail");
      return FAIL;
    }
    ObjectNode node = header("controls", name, "pass");
    node.put("sha256", ControlLibrary.sha256(library));
    out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
    return PASS;
  }

  private static int init(Path dir, Map<String, String> options, PrintStream out)
      throws IOException {
    String packId = options.get("--pack-id");
    String standardId = options.get("--standard");
    if (packId == null || standardId == null || Files.exists(dir.resolve(PackContent.MANIFEST))) {
      return usage(out);
    }
    Files.createDirectories(dir.resolve("rules"));
    Map<String, Object> manifest = new LinkedHashMap<>();
    manifest.put("schemaVersion", "1.0");
    manifest.put("packId", packId);
    manifest.put("packVersion", options.getOrDefault("--version", "0.1.0"));
    manifest.put(
        "standard",
        Map.of(
            "standardId",
            standardId,
            "name",
            standardId,
            "version",
            "1.0",
            "effectiveDate",
            "2026-01-01"));
    manifest.put(
        "assessmentTypes", List.of(Map.of("typeId", "readiness", "name", "Readiness assessment")));
    manifest.put(
        "sourceRegister",
        Map.of(
            "registerEntryId",
            "SRC-" + standardId,
            "status",
            "available",
            "documents",
            List.of(
                Map.of(
                    "documentId",
                    standardId + "-STD",
                    "documentVersion",
                    "1.0",
                    "kind",
                    "standard"))));
    manifest.put(
        "licensing",
        Map.of(
            "usageRights",
            "reference_ids_only",
            "fullTextPermitted",
            false,
            "reference",
            "Set from the source register"));
    manifest.put(
        "contents",
        Map.of(
            "requirementCatalogue",
            "catalogue.json",
            "rules",
            List.of(),
            "evidenceDefinitions",
            "evidence-definitions.json",
            "statusMapping",
            "status-mapping.json"));
    manifest.put(
        "compatibility", Map.of("platformApi", ">=1.0.0 <2.0.0", "rulesRuntime", ">=1.0.0 <2.0.0"));
    manifest.put("executableExtensions", List.of());
    manifest.put("approval", Map.of("status", "draft"));
    Files.writeString(
        dir.resolve(PackContent.MANIFEST),
        Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest) + "\n",
        StandardCharsets.UTF_8);
    ObjectNode node = header("init", packId, "pass");
    node.put("directory", dir.toString());
    out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
    return PASS;
  }

  /**
   * The register next to the packs ({@code <dir>/../source-register.json}) unless --register is
   * given.
   */
  private static SourceRegister register(Path dir, Map<String, String> options) throws IOException {
    Path file =
        options.containsKey("--register")
            ? Path.of(options.get("--register"))
            : dir.toAbsolutePath().getParent().resolve("source-register.json");
    return SourceRegister.load(file);
  }

  private static int finish(PrintStream out, String command, PackContent pack, Report report) {
    report(
        out,
        command,
        pack.packId() + "@" + pack.packVersion(),
        report.issues(),
        report.passed() ? "pass" : "fail");
    return report.passed() ? PASS : FAIL;
  }

  private static void report(
      PrintStream out, String command, String pack, List<Issue> issues, String status) {
    ObjectNode node = header(command, pack, status);
    ArrayNode list = node.putArray("issues");
    for (Issue i : issues) {
      list.addObject()
          .put("code", i.code())
          .put("file", i.file())
          .put("location", i.location())
          .put("message", i.message());
    }
    out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
  }

  private static ObjectNode header(String command, String pack, String status) {
    ObjectNode node = Json.MAPPER.createObjectNode();
    node.put("tool", "psc-pack");
    node.put("command", command);
    node.put("pack", pack);
    node.put("status", status);
    return node;
  }

  private static Map<String, String> options(String[] args) {
    Map<String, String> options = new LinkedHashMap<>();
    for (int i = 1; i < args.length - 1; i++) {
      if (args[i].startsWith("--")) {
        options.put(args[i], args[i + 1]);
      }
    }
    return options;
  }

  private static int usage(PrintStream out) {
    out.println(
        "{\"tool\":\"psc-pack\",\"status\":\"error\",\"usage\":\"psc-pack <validate|lint|test|compat|bundle> <packDir>"
            + " [--register file] [--out dir] | diff <bundleA> <bundleB> | controls <file> [--packs dir] | init <dir> --pack-id id --standard id\"}");
    return ENVIRONMENT;
  }
}
