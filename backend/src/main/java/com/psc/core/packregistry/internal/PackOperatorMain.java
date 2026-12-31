package com.psc.core.packregistry.internal;

import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.pack.bundle.PackSignatures;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pack operator command (ADR-0033 §4), for local bootstrap and tests only (ADR-0034 §8): it refuses
 * to run unless {@code SPRING_PROFILES_ACTIVE} includes {@code local} or {@code test}. Connects as
 * the {@code psc_pack_admin} role; configuration comes from the environment: {@code PSC_DB_URL},
 * {@code PSC_DB_PACK_ADMIN_PASSWORD}, {@code PSC_PACK_ARTIFACT_DIR}, {@code PSC_PACK_TRUSTED_KEYS}.
 *
 * <pre>
 * WHO is a namespaced identity, {@code email:<address>} or {@code workforce:<subject>} (review 1.3c
 * M5).
 *
 *   install  --pack ID --version V --sha256 HEX --operator WHO
 *   advisory --pack ID --version V --severity S --description TEXT [--affected R1,R2] --operator WHO
 *   withdraw --pack ID --version V --operator WHO
 *   entitle  --tenant UUID --pack ID --operator WHO
 *   revoke   --tenant UUID --pack ID --operator WHO
 *   sync-sources --file PATH --operator WHO
 *   install-controls --file PATH --sha256 HEX --operator WHO
 * </pre>
 */
public final class PackOperatorMain {

  private PackOperatorMain() {}

  public static void main(String[] args) {
    int code = 2;
    try {
      code = run(args, System.getenv(), System.out);
    } finally {
      // Unexpected failures exit 2 (environment error), never 1 (refused) (review 1.4 L5).
      System.exit(code);
    }
  }

  static int run(String[] args, Map<String, String> env, PrintStream out) {
    // Dev/test bootstrap only (ADR-0034 §8): production uses the admin listener.
    if (!devProfile(env.getOrDefault("SPRING_PROFILES_ACTIVE", ""))) {
      out.println(
          "{\"tool\":\"pack-operator\",\"status\":\"error\","
              + "\"message\":\"the pack operator command runs only with the local or test profile;"
              + " use the admin listener\"}");
      return 2;
    }
    if (args.length == 0) {
      out.println(
          "{\"tool\":\"pack-operator\",\"status\":\"error\",\"message\":\"command required\"}");
      return 2;
    }
    Map<String, String> o = options(Arrays.copyOfRange(args, 1, args.length));
    try {
      PackOperator operator = operator(env);
      String who = o.getOrDefault("--operator", "");
      switch (args[0]) {
        case "install" -> {
          var installed =
              operator.install(
                  o.getOrDefault("--pack", ""),
                  o.getOrDefault("--version", ""),
                  o.getOrDefault("--sha256", ""),
                  who);
          out.println(
              "{\"tool\":\"pack-operator\",\"status\":\"pass\",\"versionId\":\""
                  + installed.versionId()
                  + "\"}");
        }
        case "advisory" ->
            operator.raiseAdvisory(
                o.getOrDefault("--pack", ""),
                o.getOrDefault("--version", ""),
                o.getOrDefault("--severity", ""),
                o.getOrDefault("--description", ""),
                o.containsKey("--affected") ? List.of(o.get("--affected").split(",")) : List.of(),
                who);
        case "withdraw" ->
            operator.withdraw(o.getOrDefault("--pack", ""), o.getOrDefault("--version", ""), who);
        case "entitle" ->
            operator.entitle(
                UUID.fromString(o.getOrDefault("--tenant", "")), o.getOrDefault("--pack", ""), who);
        case "revoke" ->
            operator.revoke(
                UUID.fromString(o.getOrDefault("--tenant", "")), o.getOrDefault("--pack", ""), who);
        case "sync-sources" -> operator.syncSources(Path.of(o.getOrDefault("--file", "")), who);
        case "install-controls" ->
            operator.installControls(
                Path.of(o.getOrDefault("--file", "")), o.getOrDefault("--sha256", ""), who);
        default -> {
          out.println(
              "{\"tool\":\"pack-operator\",\"status\":\"error\",\"message\":\"unknown command\"}");
          return 2;
        }
      }
      if (!"install".equals(args[0])) {
        out.println("{\"tool\":\"pack-operator\",\"status\":\"pass\"}");
      }
      return 0;
    } catch (OperatorException e) {
      out.println(
          "{\"tool\":\"pack-operator\",\"status\":\"refused\",\"code\":\"" + e.code() + "\"}");
      // What the operator needs to repair the pack; the output may end in a log, so also cleaned.
      e.issues().forEach(issue -> out.println(DlpRuleset.packaged().storable(issue)));
      return 1;
    } catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException e) {
      out.println(
          "{\"tool\":\"pack-operator\",\"status\":\"error\",\"message\":\"configuration error\"}");
      return 2;
    }
  }

  static PackOperator operator(Map<String, String> env)
      throws GeneralSecurityException, java.io.IOException {
    String url = required(env, "PSC_DB_URL");
    // Always the pack operator role (review 1.3c M6): never another role's credentials.
    String user = "psc_pack_admin";
    String password = required(env, "PSC_DB_PACK_ADMIN_PASSWORD");
    Path artifacts = Path.of(required(env, "PSC_PACK_ARTIFACT_DIR"));
    var keys =
        PackSignatures.trustedKeys(
            Files.readAllBytes(Path.of(required(env, "PSC_PACK_TRUSTED_KEYS"))));
    return new PackOperator(
        () -> DriverManager.getConnection(url, user, password),
        artifacts,
        PackSignatures.verifier(keys));
  }

  static boolean devProfile(String activeProfiles) {
    for (String profile : activeProfiles.split(",")) {
      String p = profile.strip();
      if ("local".equals(p) || "test".equals(p)) {
        return true;
      }
    }
    return false;
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }

  private static Map<String, String> options(String[] args) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < args.length; i += 2) {
      map.put(args[i], args[i + 1]);
    }
    return map;
  }
}
