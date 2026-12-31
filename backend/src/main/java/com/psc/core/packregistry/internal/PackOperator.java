package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.internal.persistence.OperatorStore;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.pack.bundle.Bundle;
import com.psc.pack.bundle.PackSignature;
import com.psc.pack.bundle.PackVerifier;
import com.psc.pack.cli.PscPack;
import com.psc.pack.json.Json;
import com.psc.pack.model.Issue;
import com.psc.pack.rules.RulesRuntime;
import com.psc.pack.schema.PackSchemas;
import com.psc.pack.semver.Semver;
import com.psc.pack.source.SourceRegister;
import com.psc.pack.validate.ControlLibrary;
import com.psc.pack.validate.PackChecks;
import com.psc.pack.validate.PackContent;
import com.psc.pack.validate.PackValidator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Operator commands for the pack registry (ADR-0033 §4–7). Interim until the admin listener: run by
 * a platform operator with the {@code psc_pack_admin} database role; every outcome is written to
 * the platform audit trail. Installation verifies, in order: fixed artifact location, operator
 * digest, trusted signature, canonical bundle, schemas and cross-references, source register,
 * approvals, lint and regression cases, compatibility, and that the operator is not an approver.
 */
public final class PackOperator {

  /** Opens a connection of the pack operator role (transactions are managed here). */
  @FunctionalInterface
  public interface Connections {
    Connection open() throws SQLException;
  }

  /**
   * Opens the database write grant for one change (admin listener, ADR-0034 amendment 2); called in
   * the change's transaction before its first write. A gated operator without a grant cannot write:
   * the database refuses.
   */
  @FunctionalInterface
  public interface Gate {
    void open(OperatorStore store) throws SQLException;

    /** No grant: for request-time checks, which write nothing. */
    Gate NONE = store -> {};
  }

  /** Code of a database failure (not a refusal; the caller's transaction should roll back). */
  public static final String DATABASE_ERROR = "DATABASE_ERROR";

  /**
   * Deterministic database refusals (constraint violations, class 23; {@code psc:} trigger and
   * function errors, P0001) are refusals; anything else is a database failure the caller rolls back
   * (re-review 2, finding 4).
   */
  static String databaseCode(SQLException e) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    return state.startsWith("23") || "P0001".equals(state) ? "DATABASE_REFUSED" : DATABASE_ERROR;
  }

  /** Result of a successful installation. */
  public record Installed(UUID versionId, String packId, String packVersion, String sha256) {}

  private static final Logger LOG = LoggerFactory.getLogger(PackOperator.class);

  /** Same as the schema identifier (common.schema.json), so every valid pack can be installed. */
  private static final Pattern PACK_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$");

  /** Same as the schema semver. */
  private static final Pattern VERSION =
      Pattern.compile("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(-[0-9A-Za-z.-]+)?$");

  private static final Pattern SHA256 = Pattern.compile("^[a-f0-9]{64}$");

  /**
   * Installer attribution: one namespaced operator (dev/test command) or comma-separated operator
   * ids (admin listener); fits installed_by.
   */
  private static final Pattern INSTALLED_BY =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._@,:|+%-]{0,127}$");

  private final Connections connections;

  /** A caller's open transaction to join (admin approvals), or null to manage transactions here. */
  private final Connection joined;

  /** The admin listener's gate, or null for the dev/test command (direct writes). */
  private final Gate gate;

  private final Path artifactDir;
  private final PackVerifier verifier;
  private final PackSchemas schemas = new PackSchemas();

  public PackOperator(Connections connections, Path artifactDir, PackVerifier verifier) {
    this(connections, null, null, artifactDir, verifier);
  }

  /**
   * An operator for the admin listener ({@code psc_admin}) in its own transactions: every write
   * goes through the gated database functions under the grant {@code gate} opens.
   */
  public static PackOperator gated(
      Connections connections, Gate gate, Path artifactDir, PackVerifier verifier) {
    return new PackOperator(connections, null, gate, artifactDir, verifier);
  }

  /**
   * An operator that works inside the caller's open transaction on {@code joined} (ADR-0034 §5: an
   * approval and the action it performs commit or roll back together). Each change runs under a
   * savepoint; a refusal rolls back to it (and the write grant {@code gate} opened in it) and is
   * audited in the same transaction. Writes are gated as for {@link #gated}.
   */
  public static PackOperator joining(
      Connection joined, Gate gate, Path artifactDir, PackVerifier verifier) {
    return new PackOperator(
        () -> {
          throw new SQLException("joined operator opens no connections");
        },
        joined,
        gate,
        artifactDir,
        verifier);
  }

  private PackOperator(
      Connections connections,
      Connection joined,
      Gate gate,
      Path artifactDir,
      PackVerifier verifier) {
    this.connections = connections;
    this.joined = joined;
    this.gate = gate;
    this.artifactDir = artifactDir.toAbsolutePath().normalize();
    this.verifier = verifier;
  }

  /** Installs a signed bundle from the artifact directory and publishes it. */
  public Installed install(
      String packId, String packVersion, String expectedSha256, String operator)
      throws OperatorException {
    return install(packId, packVersion, expectedSha256, List.of(Set.of(operator)), operator, false);
  }

  /**
   * Installs (or, with {@code dryRun}, only checks) a bundle on behalf of the acting operators,
   * each given by its namespaced identities: none may be an author or approver of the pack, and
   * each must be comparable with the pack's principals (ADR-0034 §5, review 1.3c M5). {@code
   * installedBy} is the attribution recorded on the version (operator ids). A dry run runs every
   * check and rolls back.
   */
  public Installed install(
      String packId,
      String packVersion,
      String expectedSha256,
      List<Set<String>> operators,
      String installedBy,
      boolean dryRun)
      throws OperatorException {
    String operator = describe(operators);
    boolean[] recorded = {false};
    try {
      return doInstall(
          packId, packVersion, expectedSha256, operators, installedBy, dryRun, recorded);
    } finally {
      // Any outcome not recorded below (an unexpected runtime failure) is still audited (L5).
      if (!recorded[0]) {
        refuse(
            "installPack",
            new OperatorException("UNEXPECTED_ERROR", "installation failed unexpectedly"),
            Map.of("packId", packId, "packVersion", packVersion, "operator", operator));
      }
    }
  }

  private Installed doInstall(
      String packId,
      String packVersion,
      String expectedSha256,
      List<Set<String>> operators,
      String installedBy,
      boolean dryRun,
      boolean[] recorded)
      throws OperatorException {
    String operator = describe(operators);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("packId", packId);
    details.put("packVersion", packVersion);
    details.put("operator", operator);
    details.put("installedBy", installedBy);
    if (dryRun) {
      details.put("dryRun", true);
    }
    try {
      validActors(operators);
      require(
          installedBy != null && INSTALLED_BY.matcher(installedBy).matches(),
          "INVALID_INPUT",
          "invalid installer attribution");
      require(PACK_ID.matcher(packId).matches(), "INVALID_INPUT", "invalid pack id");
      require(VERSION.matcher(packVersion).matches(), "INVALID_INPUT", "invalid pack version");
      require(SHA256.matcher(expectedSha256).matches(), "INVALID_INPUT", "invalid sha256");
      Path bundlePath = artifactDir.resolve(Bundle.fileName(packId, packVersion)).normalize();
      require(
          artifactDir.equals(bundlePath.getParent()),
          "INVALID_INPUT",
          "bundle outside the artifact directory");
      byte[] bytes = read(bundlePath, Bundle.MAX_BYTES);
      String digest = Bundle.sha256Hex(bytes);
      require(
          MessageDigest.isEqual(
              digest.getBytes(StandardCharsets.US_ASCII),
              expectedSha256.getBytes(StandardCharsets.US_ASCII)),
          "DIGEST_MISMATCH",
          "bundle digest differs from the expected SHA-256");
      PackSignature signature =
          PackSignature.fromJson(read(Path.of(bundlePath + ".sig"), 16 * 1024));
      require(
          verifier.verify(signature, digest),
          "SIGNATURE_INVALID",
          "signature is not valid for a trusted key");
      details.put("bundleSha256", digest);
      details.put("signingKeyId", signature.keyId());
      PackContent pack = Bundle.read(bytes);
      require(
          packId.equals(pack.packId()) && packVersion.equals(pack.packVersion()),
          "PACK_MISMATCH",
          "bundle manifest names another pack or version");
      try (Tx tx = new Tx()) {
        OperatorStore store = tx.store();
        store.lockPack(packId);
        require(
            store.version(packId, packVersion).isEmpty(),
            "ALREADY_INSTALLED",
            "version already installed");
        Semver requested = Semver.parse(packVersion);
        for (String installed : store.installedVersions(packId)) {
          require(
              requested.compareTo(Semver.parse(installed)) > 0,
              "VERSION_NOT_NEWER",
              "only versions newer than every installed version can be installed ("
                  + installed
                  + ")");
        }
        List<Issue> issues = new PackValidator(schemas).validate(pack, register(store));
        RulesRuntime runtime = RulesRuntime.forVersion(RulesRuntime.CURRENT);
        if (issues.isEmpty()) {
          issues.addAll(PackChecks.lint(pack, runtime));
          issues.addAll(PackChecks.test(pack, runtime));
        }
        if (issues.isEmpty()) {
          issues.addAll(compat(pack, runtime));
        }
        if (!issues.isEmpty()) {
          // Messages and file names can repeat values of the pack: the audit gets the kinds only.
          Map<String, Integer> kinds = new TreeMap<>();
          issues.forEach(i -> kinds.merge(i.code(), 1, Integer::sum));
          details.put("issues", kinds);
          throw new OperatorException(
              "VALIDATION_FAILED",
              issues.size() + " validation issue(s)",
              issues.stream()
                  .map(i -> i.code() + " " + i.file() + " " + i.message())
                  .limit(50)
                  .toList());
        }
        requireSeparation(approvers(pack), operators);
        if (dryRun) {
          recorded[0] = true;
          return new Installed(null, packId, packVersion, digest);
        }
        tx.openGate(store);
        UUID versionId = store(store, pack, digest, signature, runtime, installedBy);
        store.audit("installPack", "success", auditJson(details));
        tx.commit();
        recorded[0] = true;
        return new Installed(versionId, packId, packVersion, digest);
      }
    } catch (OperatorException e) {
      recorded[0] = true;
      refuse("installPack", e, details);
      throw e;
    } catch (IOException | SQLException | JacksonException | IllegalArgumentException e) {
      recorded[0] = true;
      boolean canonical = e.getMessage() != null && e.getMessage().contains("canonical");
      // Database failures are not refusals: callers roll back and may retry (re-review N-L5).
      String code =
          e instanceof SQLException sql
              ? databaseCode(sql)
              : canonical ? "NOT_CANONICAL" : "INSTALL_ERROR";
      OperatorException failure =
          new OperatorException(code, "installation failed: " + e.getClass().getSimpleName());
      refuse("installPack", failure, details);
      throw failure;
    }
  }

  private static List<Issue> compat(PackContent pack, RulesRuntime runtime) {
    return PscPack.compat(pack, PscPack.PLATFORM_API, runtime.version());
  }

  private UUID store(
      OperatorStore store,
      PackContent pack,
      String digest,
      PackSignature signature,
      RulesRuntime runtime,
      String operator)
      throws SQLException {
    PackRows rows = PackRows.derive(pack);
    PackRows.Version v = rows.version();
    store.ensurePack(v.packId(), v.standardId(), v.name());
    var registered = store.runtimeDigests(runtime.version());
    if (registered.isPresent()
        && (!registered.get()[0].equals(runtime.libraryDigest())
            || !registered.get()[1].equals(runtime.factSchemaDigest()))) {
      // Same version number, different behaviour: never silently reuse a pinned version (L1).
      throw new SQLException(
          "rules runtime " + runtime.version() + " digest differs from the registered one");
    }
    store.ensureRuntime(runtime.version(), runtime.libraryDigest(), runtime.factSchemaDigest());
    store.supersedePublished(v.packId());
    UUID versionId = UUID.randomUUID();
    store.insertVersion(
        versionId,
        v.packId(),
        v.packVersion(),
        v.standardVersion(),
        digest,
        signature.keyId(),
        signature.signature(),
        v.manifest(),
        v.platformApi(),
        v.rulesRuntime(),
        operator);
    for (PackRows.Artefact a : rows.artefacts()) {
      store.insertArtefact(versionId, a.path(), a.kind(), a.content());
    }
    for (PackRows.Requirement r : rows.requirements()) {
      store.insertRequirement(
          versionId,
          r.requirementId(),
          r.parentId(),
          r.level(),
          r.shortTitle(),
          r.critical(),
          r.assessable(),
          r.ordinal());
    }
    for (PackRows.Procedure p : rows.procedures()) {
      store.insertProcedure(
          versionId, p.procedureId(), p.requirementId(), p.procedureTypes().toArray(String[]::new));
    }
    for (PackRows.Rule r : rows.rules()) {
      store.insertRule(
          versionId,
          r.ruleId(),
          r.ruleVersion(),
          r.ruleType(),
          r.requirementIds().toArray(String[]::new),
          r.rulesRuntime(),
          r.definition());
    }
    return versionId;
  }

  /** Every approver named in the manifest, rules and paraphrases. */
  static Set<String> approvers(PackContent pack) {
    Set<String> ids = new HashSet<>();
    for (JsonNode file : pack.files().values()) {
      collectApprovers(file, ids);
    }
    return ids;
  }

  /** Marks a stored principal that is not in the namespaced format (it cannot be compared). */
  private static final String UNVERIFIABLE = "unverifiable:";

  /**
   * A principal in canonical form; a value that is not a valid principal (for example a version
   * installed before the namespaced format) is marked unverifiable, so the separation check fails
   * closed instead of matching nothing (review M5, finding M-1).
   */
  private static String canonical(String value) {
    String c = PackValidator.canonicalPrincipal(value);
    return c == null ? UNVERIFIABLE + value : c;
  }

  private static String describe(List<Set<String>> operators) {
    return operators.stream()
        .map(ids -> String.join("+", new java.util.TreeSet<>(ids)))
        .collect(java.util.stream.Collectors.joining(","));
  }

  /** Every acting operator has at least one identity, each a namespaced principal. */
  private static void validActors(List<Set<String>> operators) throws OperatorException {
    require(!operators.isEmpty(), "INVALID_INPUT", "operator required");
    for (Set<String> ids : operators) {
      require(!ids.isEmpty(), "INVALID_INPUT", "operator required");
      for (String id : ids) {
        require(
            id.length() <= 330 && PackValidator.canonicalPrincipal(id) != null,
            "INVALID_INPUT",
            "invalid operator id");
      }
    }
  }

  /**
   * Separation of duties against the pack's authors and approvers (ADR-0034 §5, review 1.3c M5): no
   * acting operator may be one of the principals, and when the pack names e-mail principals every
   * acting operator needs a verified e-mail identity to compare (fail closed).
   */
  static void requireSeparation(Set<String> principals, List<Set<String>> operators)
      throws OperatorException {
    // No principals at all, or any that cannot be compared: refuse (finding M-1).
    require(
        !principals.isEmpty() && principals.stream().noneMatch(p -> p.startsWith(UNVERIFIABLE)),
        "SOD_UNVERIFIABLE",
        "the pack's authors and approvers cannot be compared with the acting operators");
    boolean emailPrincipals = principals.stream().anyMatch(p -> p.startsWith("email:"));
    boolean workforcePrincipals = principals.stream().anyMatch(p -> p.startsWith("workforce:"));
    for (Set<String> ids : operators) {
      Set<String> canonicalIds = new HashSet<>();
      for (String id : ids) {
        canonicalIds.add(canonical(id));
      }
      require(
          java.util.Collections.disjoint(canonicalIds, principals),
          "SOD_VIOLATION",
          "an acting operator is an author or approver of the pack");
      // Each kind of principal the pack names needs an identity of that kind (finding L-4).
      require(
          (!emailPrincipals || canonicalIds.stream().anyMatch(i -> i.startsWith("email:")))
              && (!workforcePrincipals
                  || canonicalIds.stream().anyMatch(i -> i.startsWith("workforce:"))),
          "SOD_UNVERIFIABLE",
          "an acting operator has no identity to compare with the pack's principals");
    }
  }

  private static void collectApprovers(JsonNode node, Set<String> ids) {
    if (node.isObject()) {
      for (JsonNode a : node.path("approval").path("approvers")) {
        ids.add(canonical(a.path("principalId").asString("")));
      }
      if (node.path("approval").has("authoredBy")) {
        ids.add(canonical(node.path("approval").path("authoredBy").asString("")));
      }
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        if (!"approval".equals(e.getKey())) {
          collectApprovers(e.getValue(), ids);
        }
      }
    } else if (node.isArray()) {
      node.forEach(n -> collectApprovers(n, ids));
    }
  }

  /** Raises an advisory on a published or superseded version (FR-PACK-10). */
  public void raiseAdvisory(
      String packId,
      String packVersion,
      String severity,
      String description,
      List<String> affectedRequirementIds,
      String operator)
      throws OperatorException {
    Map<String, Object> details =
        Map.of(
            "packId",
            packId,
            "packVersion",
            packVersion,
            "severity",
            severity,
            "operator",
            operator);
    transition(
        "raiseAdvisory",
        details,
        store -> {
          require(
              PackValidator.canonicalPrincipal(operator) != null,
              "INVALID_INPUT",
              "invalid operator id");
          require(
              Set.of("low", "medium", "high", "critical").contains(severity),
              "INVALID_INPUT",
              "invalid severity");
          require(
              !description.isBlank() && description.length() <= 4000,
              "INVALID_INPUT",
              "invalid description");
          require(
              !DlpRuleset.packaged().prohibited(description)
                  && affectedRequirementIds.stream().noneMatch(DlpRuleset.packaged()::prohibited),
              "INVALID_INPUT",
              "a text contains data that must not be stored");
          var version =
              store
                  .version(packId, packVersion)
                  .orElseThrow(() -> new OperatorException("NOT_FOUND", "unknown pack version"));
          require(
              store.raiseAdvisory(
                      version.id(),
                      severity,
                      description,
                      affectedRequirementIds.toArray(String[]::new),
                      operator)
                  >= 0,
              "INVALID_STATE",
              "advisories apply to published or superseded versions");
        });
  }

  /** Withdraws a version that is under advisory; withdrawn versions can never be pinned. */
  public void withdraw(String packId, String packVersion, String operator)
      throws OperatorException {
    withdraw(packId, packVersion, List.of(Set.of(operator)));
  }

  /** Withdraws a version under advisory on behalf of every acting operator identity. */
  public void withdraw(String packId, String packVersion, List<Set<String>> operators)
      throws OperatorException {
    String operator = describe(operators);
    Map<String, Object> details =
        Map.of("packId", packId, "packVersion", packVersion, "operator", operator);
    transition(
        "withdrawPack",
        details,
        store -> {
          validActors(operators);
          var version =
              store
                  .version(packId, packVersion)
                  .orElseThrow(() -> new OperatorException("NOT_FOUND", "unknown pack version"));
          // Like installation: no acting operator may be an author or approver (review 1.3c L8).
          Set<String> approvers = new HashSet<>();
          for (String file : store.artefacts(version.id())) {
            collectApprovers(Json.MAPPER.readTree(file), approvers);
          }
          requireSeparation(approvers, operators);
          require(
              store.withdraw(version.id()),
              "INVALID_STATE",
              "only versions under advisory can be withdrawn");
        });
  }

  /**
   * Request-time separation check for a withdrawal (review M5, finding L-3): reads the version's
   * stored files and applies {@link #requireSeparation}; changes nothing.
   */
  public void checkWithdrawal(String packId, String packVersion, List<Set<String>> operators)
      throws OperatorException {
    try (Tx tx = new Tx()) {
      validActors(operators);
      OperatorStore store = tx.store();
      var version =
          store
              .version(packId, packVersion)
              .orElseThrow(() -> new OperatorException("NOT_FOUND", "unknown pack version"));
      Set<String> approvers = new HashSet<>();
      for (String file : store.artefacts(version.id())) {
        collectApprovers(Json.MAPPER.readTree(file), approvers);
      }
      requireSeparation(approvers, operators);
    } catch (SQLException | JacksonException e) {
      throw new OperatorException(
          e instanceof SQLException sql ? databaseCode(sql) : "OPERATOR_ERROR",
          "withdrawal check failed: " + e.getClass().getSimpleName());
    }
  }

  /** Entitles a tenant to a pack (FR-PACK-05). */
  public void entitle(UUID tenantId, String packId, String operator) throws OperatorException {
    Map<String, Object> details =
        Map.of("tenantId", tenantId.toString(), "packId", packId, "operator", operator);
    transition(
        "entitlePack",
        details,
        store -> {
          require(
              PackValidator.canonicalPrincipal(operator) != null,
              "INVALID_INPUT",
              "invalid operator id");
          require(store.tenantExists(tenantId), "NOT_FOUND", "unknown tenant");
          require(store.packExists(packId), "NOT_FOUND", "unknown pack");
          store.entitle(tenantId, packId, operator);
        });
  }

  public void revoke(UUID tenantId, String packId, String operator) throws OperatorException {
    Map<String, Object> details =
        Map.of("tenantId", tenantId.toString(), "packId", packId, "operator", operator);
    transition(
        "revokePackEntitlement",
        details,
        store -> {
          require(
              PackValidator.canonicalPrincipal(operator) != null,
              "INVALID_INPUT",
              "invalid operator id");
          require(store.revoke(tenantId, packId) > 0, "NOT_FOUND", "no such entitlement");
        });
  }

  /** Loads the machine-readable source register into the platform table. */
  public int syncSources(Path registerFile, String operator) throws OperatorException {
    int[] count = {0};
    transition(
        "syncSourceRegister",
        Map.of("operator", operator),
        store -> {
          require(
              PackValidator.canonicalPrincipal(operator) != null,
              "INVALID_INPUT",
              "invalid operator id");
          JsonNode root;
          try {
            root = Json.parse(read(registerFile, 1024 * 1024));
          } catch (IOException e) {
            throw new OperatorException("INVALID_INPUT", "cannot read register file");
          }
          SourceRegister.fromJson(root);
          List<String> present = new ArrayList<>();
          root.path("entries").forEach(e -> present.add(e.path("registerEntryId").asString("")));
          store.blockMissingSources(present.toArray(String[]::new));
          for (JsonNode e : root.path("entries")) {
            store.upsertSource(
                e.path("registerEntryId").asString(""),
                e.path("standardId").asString(""),
                e.path("name").asString(""),
                e.path("status").asString(""),
                e.has("note") ? e.path("note").asString("") : null);
            count[0]++;
          }
        });
    return count[0];
  }

  /**
   * Puts a version of the common control library into use (FR-MULTI-02, ADR-0035): approved by two
   * people, none of them the author or the operator, with every requirement known to the installed
   * packs it is meant for. Local command only until a signed library exists.
   */
  public void installControls(Path file, String expectedSha256, String operator)
      throws OperatorException {
    transition(
        "installControlLibrary",
        Map.of("sha256", expectedSha256, "operator", operator),
        store -> {
          validActors(List.of(Set.of(operator)));
          JsonNode library;
          try {
            library = Json.parse(read(file, 5L * 1024 * 1024));
          } catch (IOException e) {
            throw new OperatorException("INVALID_INPUT", "cannot read the library file");
          }
          String sha256 = ControlLibrary.sha256(library);
          require(sha256.equals(expectedSha256), "DIGEST_MISMATCH", "another file was expected");
          store.lockPack("control-library");
          Map<String, Map<String, Set<String>>> installed = store.assessableRequirements();
          List<Issue> issues =
              ControlLibrary.validate(
                  "control library", library, schemas, id -> installed.getOrDefault(id, Map.of()));
          require(
              issues.isEmpty(),
              "VALIDATION_FAILED",
              issues.stream().map(Issue::code).distinct().toList().toString());
          Set<String> approvers = new HashSet<>();
          collectApprovers(library, approvers);
          requireSeparation(approvers, List.of(Set.of(operator)));
          Semver version = Semver.parse(library.path("libraryVersion").asString(""));
          for (String earlier :
              store.controlLibraryVersions(library.path("libraryId").asString(""))) {
            require(
                version.compareTo(Semver.parse(earlier)) > 0,
                "VERSION_NOT_NEWER",
                "only versions newer than every installed version can be installed ("
                    + earlier
                    + ")");
          }
          store.insertControlLibrary(library, sha256, operator);
        });
  }

  /** One unit of work: an own transaction, or a savepoint in the joined transaction. */
  private final class Tx implements AutoCloseable {
    private final Connection c;
    private final Savepoint savepoint;
    private boolean done;

    Tx() throws SQLException {
      if (joined != null) {
        c = joined;
        savepoint = c.setSavepoint();
      } else {
        c = connections.open();
        savepoint = null;
        c.setAutoCommit(false);
      }
    }

    /** A store on this unit's connection: gated on the admin listener. */
    OperatorStore store() {
      return new OperatorStore(c, gate != null);
    }

    /** Opens the write grant (admin listener) before the first write. */
    void openGate(OperatorStore store) throws SQLException {
      if (gate != null) {
        gate.open(store);
      }
    }

    void commit() throws SQLException {
      if (savepoint != null) {
        c.releaseSavepoint(savepoint);
      } else {
        c.commit();
      }
      done = true;
    }

    @Override
    public void close() throws SQLException {
      try {
        if (!done) {
          if (savepoint != null) {
            c.rollback(savepoint);
          } else {
            c.rollback();
          }
        }
      } finally {
        if (savepoint == null) {
          c.close();
        }
      }
    }
  }

  @FunctionalInterface
  private interface StoreAction {
    void run(OperatorStore store) throws OperatorException, SQLException;
  }

  private void transition(String action, Map<String, Object> details, StoreAction work)
      throws OperatorException {
    boolean recorded = false;
    try (Tx tx = new Tx()) {
      OperatorStore store = tx.store();
      tx.openGate(store);
      work.run(store);
      store.audit(action, "success", auditJson(details));
      tx.commit();
      recorded = true;
    } catch (OperatorException e) {
      recorded = true;
      refuse(action, e, details);
      throw e;
    } catch (SQLException | IllegalArgumentException | JacksonException e) {
      recorded = true;
      OperatorException failure =
          new OperatorException(
              e instanceof SQLException sql ? databaseCode(sql) : "OPERATOR_ERROR",
              action + " failed: " + e.getClass().getSimpleName());
      refuse(action, failure, details);
      throw failure;
    } finally {
      if (!recorded) {
        refuse(
            action,
            new OperatorException("UNEXPECTED_ERROR", action + " failed unexpectedly"),
            details);
      }
    }
  }

  /**
   * Records a refusal in its own transaction, or in the joined one (the change itself was rolled
   * back).
   */
  private void refuse(String action, OperatorException e, Map<String, Object> details) {
    Map<String, Object> d = new HashMap<>(details);
    d.put("code", e.code());
    d.put("reason", e.getMessage());
    try {
      if (joined != null) {
        // The change was rolled back to its savepoint; the refusal commits with the caller.
        new OperatorStore(joined).audit(action, "denied", auditJson(d));
      } else {
        try (Connection c = connections.open()) {
          new OperatorStore(c).audit(action, "denied", auditJson(d));
        }
      }
    } catch (SQLException | JacksonException auditFailure) {
      // The refusal is still reported to the operator by the exception; the missing audit row is
      // logged.
      LOG.error("Could not audit refused {} ({})", action, e.code(), auditFailure);
    }
  }

  /** The last net, as in the audit of the application: no card data and no secret. */
  static String auditJson(Map<String, Object> details) {
    Map<String, Object> kept = new LinkedHashMap<>();
    details.forEach((name, value) ->
        kept.put(
            name,
            value instanceof String text ? DlpRuleset.packaged().storableDetail(text) : value));
    return Json.MAPPER.writeValueAsString(kept);
  }

  private SourceRegister register(OperatorStore store) throws SQLException {
    Map<String, SourceRegister.Entry> entries = new HashMap<>();
    for (String[] row : store.sources()) {
      entries.put(row[0], new SourceRegister.Entry(row[0], row[1], row[2]));
    }
    return new SourceRegister(entries);
  }

  private static byte[] read(Path path, long max) throws IOException {
    if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
      throw new IOException("not a regular file");
    }
    if (Files.size(path) > max) {
      throw new IOException("file too large");
    }
    return Files.readAllBytes(path);
  }

  private static void require(boolean condition, String code, String message)
      throws OperatorException {
    if (!condition) {
      throw new OperatorException(code, message);
    }
  }
}
