package com.psc.core.packregistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.packregistry.internal.OperatorException;
import com.psc.core.packregistry.internal.PackOperator;
import com.psc.core.rulesruntime.RuleEvaluations;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Users;
import com.psc.pack.bundle.Bundle;
import com.psc.pack.crypto.P256;
import com.psc.pack.rules.RuleResult;
import com.psc.pack.rules.RulesRuntime;
import com.psc.pack.validate.PackContent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Pack registry: install, refusals, lifecycle, entitlement, rule evaluations (ADR-0033). */
class PackRegistryTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private RuleEvaluations evaluations;
  @Autowired private TransactionTemplate transactions;

  @TempDir Path artifacts;

  private PackFixtures packs;
  private PackOperator operator;
  private String suffix;

  @BeforeEach
  void setUp() throws Exception {
    packs = new PackFixtures(artifacts);
    operator = packs.operator();
    operator.syncSources(
        PackFixtures.REPO.resolve("compliance-packs/source-register.json"),
        "email:ops.alice@ops.example.test");
    suffix = UUID.randomUUID().toString().substring(0, 8);
  }

  /** A uniquely named copy of a synthetic pack (tests share one database). */
  private PackContent unique(String pack) {
    String id = pack + "-" + suffix;
    return PackFixtures.edit(
            PackFixtures.load(pack), PackContent.MANIFEST, m -> m.put("packId", id))
        .files()
        .entrySet()
        .stream()
        .collect(
            java.util.stream.Collectors.collectingAndThen(
                java.util.stream.Collectors.toMap(
                    java.util.Map.Entry::getKey,
                    e -> {
                      ObjectNode copy = (ObjectNode) e.getValue().deepCopy();
                      if (copy.has("packId")) {
                        copy.put("packId", id);
                      }
                      return (JsonNode) copy;
                    }),
                PackContent::new));
  }

  private long denied(String code) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.platform_audit_event WHERE outcome = 'denied'"
            + " AND details ->> 'code' = ? AND details ->> 'packId' LIKE ?",
        code,
        "%" + suffix);
  }

  @Test
  void bothSyntheticPacksInstallWithTheSameCode() throws Exception {
    for (String name : List.of("sds-1", "sds-2")) {
      PackContent pack = unique(name);
      var installed =
          operator.install(
              pack.packId(),
              pack.packVersion(),
              packs.stage(pack),
              "email:ops.alice@ops.example.test");
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.requirement WHERE pack_version_id = ?",
                  installed.versionId()))
          .isEqualTo(pack.files().get("catalogue.json").path("requirements").size());
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.rule_version WHERE pack_version_id = ?",
                  installed.versionId()))
          .isEqualTo(pack.manifest().path("contents").path("rules").size());
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.pack_artefact WHERE pack_version_id = ?",
                  installed.versionId()))
          .isEqualTo(pack.files().size());
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'installPack' AND outcome = 'success'"
                      + " AND details ->> 'packId' = ?",
                  pack.packId()))
          .isEqualTo(1);
    }
  }

  @Test
  void tamperedOrMisdeclaredBundlesAreRefusedAndAudited() throws Exception {
    PackContent pack = unique("sds-2");
    String digest = packs.stage(pack);
    assertThatThrownBy(() ->
            operator.install(
                pack.packId(),
                pack.packVersion(),
                "0".repeat(64),
                "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("DIGEST_MISMATCH");

    byte[] tampered =
        Bundle.build(
            PackFixtures.edit(
                pack,
                "catalogue.json",
                c -> {
                  ((ObjectNode) c.path("requirements").get(1)).put("critical", false);
                  return c;
                }));
    String tamperedDigest = Bundle.sha256Hex(tampered);
    java.nio.file.Files.write(
        artifacts.resolve(Bundle.fileName(pack.packId(), pack.packVersion())), tampered);
    assertThatThrownBy(() ->
            operator.install(
                pack.packId(),
                pack.packVersion(),
                tamperedDigest,
                "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .as("bundle changed after signing")
        .isEqualTo("SIGNATURE_INVALID");

    String untrusted = packs.stage(pack, P256.generate());
    assertThatThrownBy(() ->
            operator.install(
                pack.packId(), pack.packVersion(), untrusted, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("SIGNATURE_INVALID");
    assertThat(digest).isNotEqualTo(tamperedDigest);
    assertThat(denied("DIGEST_MISMATCH")).isEqualTo(1);
    assertThat(denied("SIGNATURE_INVALID")).isEqualTo(2);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.pack_version WHERE pack_id = ?", pack.packId()))
        .isZero();
  }

  @Test
  void theAuditOfARefusedPackNamesOnlyTheKindsOfItsProblems() throws Exception {
    String card = "4111 1111 " + "1111 1111";
    String odd = "Odd-" + suffix;
    PackContent broken =
        PackFixtures.edit(
            unique("sds-1"),
            PackContent.MANIFEST,
            m -> {
              m.put("Paid with " + card, "x");
              m.put(odd, "x");
              return m;
            });
    String digest = packs.stage(broken);
    assertThatThrownBy(() ->
            operator.install(
                broken.packId(), broken.packVersion(), digest, "email:ops.alice@ops.example.test"))
        .isInstanceOfSatisfying(
            OperatorException.class,
            // The person at the screen still sees what is wrong.
            e -> assertThat(e.issues().toString()).contains(odd));
    String kept =
        Fixtures.text(
            "SELECT details::text FROM psc.platform_audit_event WHERE details ->> 'packId' = ?",
            broken.packId());
    assertThat(Json.read(kept).path("issues").path("SCHEMA").asInt()).isPositive();
    assertThat(kept).doesNotContain("4111").doesNotContain(odd);
  }

  @Test
  void invalidContentBlockedSourcesAndApproverInstallersAreRefused() throws Exception {
    PackContent blocked =
        PackFixtures.edit(
            unique("sds-1"),
            PackContent.MANIFEST,
            m -> {
              ((ObjectNode) m.path("sourceRegister")).put("registerEntryId", "SRC-PCI-DSS");
              return m;
            });
    String d1 = packs.stage(blocked);
    assertThatThrownBy(() ->
            operator.install(
                blocked.packId(), blocked.packVersion(), d1, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("VALIDATION_FAILED");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE details ->> 'packId' = ?"
                    + " AND details::text LIKE '%SOURCE_BLOCKED%'",
                blocked.packId()))
        .isEqualTo(1);

    PackContent extensions =
        PackFixtures.edit(
            unique("sds-2"),
            PackContent.MANIFEST,
            m -> {
              m.putArray("executableExtensions").add("x.jar");
              return m;
            });
    String d2 = packs.stage(extensions);
    assertThatThrownBy(() ->
            operator.install(
                extensions.packId(),
                extensions.packVersion(),
                d2,
                "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("VALIDATION_FAILED");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE details ->> 'packId' = ?"
                    + " AND details::text LIKE '%EXTENSIONS_DISABLED%'",
                extensions.packId()))
        .isEqualTo(1);

    PackContent fine = PackFixtures.withVersion(unique("sds-2"), "1.0.0");
    String d3 = packs.stage(fine);
    for (String conflicted :
        List.of(
            "email:reviewer-c@packs.example.test",
            "EMAIL:Reviewer-C@Packs.Example.Test",
            "email:synthetic-author@packs.example.test")) {
      assertThatThrownBy(() -> operator.install(fine.packId(), fine.packVersion(), d3, conflicted))
          .extracting(e -> ((OperatorException) e).code())
          .as("installer %s is an approver or the author (any case)", conflicted)
          .isEqualTo("SOD_VIOLATION");
    }
    // Review 1.3c M5: identities are namespaced, and an operator without a verified e-mail
    // cannot be compared with e-mail principals (fail closed).
    for (String bare : List.of("reviewer-c", "synthetic-author", "ops.alice")) {
      assertThatThrownBy(() -> operator.install(fine.packId(), fine.packVersion(), d3, bare))
          .extracting(e -> ((OperatorException) e).code())
          .as("un-namespaced installer %s", bare)
          .isEqualTo("INVALID_INPUT");
    }
    assertThatThrownBy(
            () -> operator.install(fine.packId(), fine.packVersion(), d3, "workforce:ops-alice-1"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("SOD_UNVERIFIABLE");
    assertThatThrownBy(() ->
            operator.install(
                "../" + fine.packId(), "1.0.0", d3, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("INVALID_INPUT");
    operator.install(fine.packId(), fine.packVersion(), d3, "email:ops.alice@ops.example.test");
    assertThatThrownBy(() ->
            operator.install(
                fine.packId(), fine.packVersion(), d3, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("ALREADY_INSTALLED");
  }

  @Test
  void nonCanonicalBundlesAreRefused() throws Exception {
    PackContent pack = unique("sds-2");
    byte[] canonical = Bundle.build(pack);
    byte[] pretty =
        new String(canonical, StandardCharsets.UTF_8)
            .replaceFirst("\\{", "{ ")
            .getBytes(StandardCharsets.UTF_8);
    String digest = packs.stageBytes(pack.packId(), pack.packVersion(), pretty, packs.trustedKey());
    assertThatThrownBy(() ->
            operator.install(
                pack.packId(), pack.packVersion(), digest, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("NOT_CANONICAL");
  }

  @Test
  void newerVersionsSupersedeAndAdvisoriesAndWithdrawalFollowTheLifecycle() throws Exception {
    PackContent v1 = unique("sds-2");
    operator.install(
        v1.packId(), v1.packVersion(), packs.stage(v1), "email:ops.alice@ops.example.test");
    PackContent v2 = PackFixtures.withVersion(v1, "1.3.0");
    operator.install(
        v2.packId(), v2.packVersion(), packs.stage(v2), "email:ops.alice@ops.example.test");
    assertThat(state(v1.packId(), "1.2.0")).isEqualTo("superseded");
    assertThat(state(v1.packId(), "1.3.0")).isEqualTo("published");

    assertThatThrownBy(
            () -> operator.withdraw(v1.packId(), "1.3.0", "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("INVALID_STATE");
    operator.raiseAdvisory(
        v1.packId(),
        "1.3.0",
        "high",
        "Synthetic defect in rule logic",
        List.of("SDS2-AC-1"),
        "email:ops.alice@ops.example.test");
    assertThat(state(v1.packId(), "1.3.0")).isEqualTo("advisory");
    operator.withdraw(v1.packId(), "1.3.0", "email:ops.alice@ops.example.test");
    assertThat(state(v1.packId(), "1.3.0")).isEqualTo("withdrawn");
  }

  @Test
  void entitledPacksAreVisibleOnlyToEntitledTenants() throws Exception {
    PackContent pack = unique("sds-1");
    operator.install(
        pack.packId(), pack.packVersion(), packs.stage(pack), "email:ops.alice@ops.example.test");
    operator.raiseAdvisory(
        pack.packId(),
        pack.packVersion(),
        "low",
        "Synthetic advisory",
        List.of(),
        "email:ops.alice@ops.example.test");
    Tenant entitled = Fixtures.tenant("pkA");
    Tenant other = Fixtures.tenant("pkB");
    operator.entitle(entitled.id(), pack.packId(), "email:ops.alice@ops.example.test");
    Browser a = Users.signIn(port, entitled, "readonly_auditor").browser();
    Browser b = Users.signIn(port, other, "org_admin").browser();
    JsonNode listA = Json.read(a.get("/api/v1/packs").body());
    OpenApiSchemas.assertValidResponse("listEntitledPacks", "200", listA);
    assertThat(listA).hasSize(1);
    assertThat(listA.get(0).path("packId").asString()).isEqualTo(pack.packId());
    assertThat(
            listA
                .get(0)
                .path("versions")
                .get(0)
                .path("advisories")
                .get(0)
                .path("severity")
                .asString())
        .isEqualTo("low");
    assertThat(Json.read(b.get("/api/v1/packs").body())).isEmpty();
    operator.revoke(entitled.id(), pack.packId(), "email:ops.alice@ops.example.test");
    assertThat(Json.read(a.get("/api/v1/packs").body())).isEmpty();
  }

  @Test
  void rulesAreEvaluatedWithThePinnedRuntimeAndRecorded() throws Exception {
    PackContent pack = unique("sds-1");
    var installed =
        operator.install(
            pack.packId(),
            pack.packVersion(),
            packs.stage(pack),
            "email:ops.alice@ops.example.test");
    UUID rule =
        Fixtures.uuid(
            "SELECT id FROM psc.rule_version WHERE pack_version_id = ? AND rule_id = 'SDS-R-APP-1.1'",
            installed.versionId());
    Tenant tenant = Fixtures.tenant("rules");
    Tenant notEntitled = Fixtures.tenant("rulesx");
    assertThatThrownBy(() ->
            TenantContextHolder.callInTenant(
                notEntitled.id(),
                () ->
                    transactions.execute(s ->
                        evaluations.evaluate(rule, RulesRuntime.CURRENT, PackFixtures.json("{}")))))
        .as("tenant not entitled to the pack")
        .isInstanceOf(IllegalArgumentException.class);
    operator.entitle(tenant.id(), pack.packId(), "email:ops.alice@ops.example.test");
    RuleEvaluations.Evaluation applicable =
        TenantContextHolder.callInTenant(
            tenant.id(),
            () ->
                transactions.execute(s ->
                    evaluations.evaluate(
                        rule,
                        RulesRuntime.CURRENT,
                        PackFixtures.json("{\"environment\":{\"stores_demo_data\":true}}"))));
    assertThat(applicable.result().outcome()).isEqualTo("applicable");
    RuleEvaluations.Evaluation missing =
        TenantContextHolder.callInTenant(
            tenant.id(),
            () ->
                transactions.execute(s ->
                    evaluations.evaluate(rule, RulesRuntime.CURRENT, PackFixtures.json("{}"))));
    assertThat(missing.result().status()).isEqualTo(RuleResult.Status.NOT_EVALUABLE);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.rule_evaluation WHERE tenant_id = ? AND rule_version_id = ?"
                    + " AND runtime_version = ?",
                tenant.id(),
                rule,
                RulesRuntime.CURRENT))
        .isEqualTo(2);
    assertThatThrownBy(() ->
            TenantContextHolder.callInTenant(
                tenant.id(),
                () ->
                    transactions.execute(
                        s -> evaluations.evaluate(rule, "9.9.9", PackFixtures.json("{}")))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            TenantContextHolder.callInTenant(
                tenant.id(),
                () ->
                    transactions.execute(s ->
                        evaluations.evaluate(
                            rule,
                            RulesRuntime.CURRENT,
                            PackFixtures.json("{\"environment\":{\"stores_demo_data\":1.5}}")))))
        .as("decimal facts are refused before evaluation")
        .isInstanceOf(IllegalArgumentException.class);
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      app.createStatement()
          .execute("SELECT set_config('app.tenant_id', '" + notEntitled.id() + "', true)");
      try (var rs = app.createStatement().executeQuery("SELECT count(*) FROM rule_evaluation")) {
        rs.next();
        assertThat(rs.getLong(1)).as("other tenant sees no evaluations").isZero();
      }
      app.rollback();
    }
    operator.raiseAdvisory(
        pack.packId(),
        pack.packVersion(),
        "critical",
        "Synthetic",
        List.of(),
        "email:ops.alice@ops.example.test");
    operator.withdraw(pack.packId(), pack.packVersion(), "email:ops.alice@ops.example.test");
    assertThatThrownBy(() ->
            TenantContextHolder.callInTenant(
                tenant.id(),
                () ->
                    transactions.execute(s ->
                        evaluations.evaluate(rule, RulesRuntime.CURRENT, PackFixtures.json("{}")))))
        .as("withdrawn pack versions are not evaluated")
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void packContentIsImmutableAndReadOnlyForTheAppRole() throws Exception {
    PackContent pack = unique("sds-2");
    var installed =
        operator.install(
            pack.packId(),
            pack.packVersion(),
            packs.stage(pack),
            "email:ops.alice@ops.example.test");
    try (Connection admin =
        DriverManager.getConnection(
            com.psc.core.support.Containers.jdbcUrl(),
            "psc_pack_admin",
            PackFixtures.PACK_ADMIN_PASSWORD)) {
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .executeUpdate(
                      "UPDATE pack_artefact SET content = '{}' WHERE pack_version_id = '"
                          + installed.versionId()
                          + "'"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .executeUpdate(
                      "UPDATE pack_version SET manifest = '{}' WHERE id = '"
                          + installed.versionId()
                          + "'"))
          .isInstanceOf(SQLException.class);
    }
    try (Connection app = Fixtures.asApp()) {
      assertThatThrownBy(() ->
              app.createStatement()
                  .executeUpdate(
                      "UPDATE pack_version SET state = 'withdrawn' WHERE id = '"
                          + installed.versionId()
                          + "'"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() ->
              app.createStatement()
                  .executeUpdate(
                      "INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES ('rogue', 'X', 'rogue')"))
          .isInstanceOf(SQLException.class);
    }
  }

  /** Review 1.4 M1: an older, never-installed version cannot replace a newer one. */
  @Test
  void olderVersionsCannotBeInstalledAfterNewerOnes() throws Exception {
    PackContent newer = PackFixtures.withVersion(unique("sds-2"), "2.0.0");
    operator.install(
        newer.packId(),
        newer.packVersion(),
        packs.stage(newer),
        "email:ops.alice@ops.example.test");
    PackContent older = PackFixtures.withVersion(newer, "1.5.0");
    String digest = packs.stage(older);
    assertThatThrownBy(() ->
            operator.install(
                older.packId(), older.packVersion(), digest, "email:ops.alice@ops.example.test"))
        .extracting(e -> ((OperatorException) e).code())
        .isEqualTo("VERSION_NOT_NEWER");
    assertThat(state(newer.packId(), "2.0.0")).isEqualTo("published");
  }

  /** Review 1.4 M4/L11: lifecycle and audit integrity hold even for the operator role itself. */
  @Test
  void theDatabaseEnforcesTheLifecycleAndTheOperatorAuditScope() throws Exception {
    PackContent pack = unique("sds-2");
    var installed =
        operator.install(
            pack.packId(),
            pack.packVersion(),
            packs.stage(pack),
            "email:ops.alice@ops.example.test");
    try (Connection admin =
        DriverManager.getConnection(
            com.psc.core.support.Containers.jdbcUrl(),
            "psc_pack_admin",
            PackFixtures.PACK_ADMIN_PASSWORD)) {
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .executeUpdate(
                      "UPDATE pack_version SET state = 'withdrawn' WHERE id = '"
                          + installed.versionId()
                          + "'"))
          .as("published -> withdrawn skips the advisory")
          .hasMessageContaining("not allowed");
      operator.raiseAdvisory(
          pack.packId(),
          pack.packVersion(),
          "high",
          "Synthetic",
          List.of(),
          "email:ops.alice@ops.example.test");
      operator.withdraw(pack.packId(), pack.packVersion(), "email:ops.alice@ops.example.test");
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .executeUpdate(
                      "UPDATE pack_version SET state = 'published' WHERE id = '"
                          + installed.versionId()
                          + "'"))
          .as("nothing leaves withdrawn")
          .hasMessageContaining("not allowed");
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .executeUpdate(
                      "INSERT INTO platform_audit_event (action, outcome) VALUES ('login', 'success')"))
          .as("no direct audit writes")
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() ->
              admin
                  .createStatement()
                  .execute("SELECT record_pack_operator_audit('login', 'success', '{}')"))
          .as("only pack operator actions")
          .hasMessageContaining("not a pack operator action");
      assertThatThrownBy(() -> admin.createStatement().executeQuery("SELECT name FROM tenant"))
          .as("operator role cannot read tenants")
          .isInstanceOf(SQLException.class);
    }
    try (Connection owner = Fixtures.asOwner()) {
      assertThatThrownBy(() ->
              owner
                  .createStatement()
                  .executeUpdate(
                      "UPDATE psc.pack_artefact SET content = '{}' WHERE pack_version_id = '"
                          + installed.versionId()
                          + "'"))
          .as("immutability trigger, not just missing grants")
          .hasMessageContaining("immutable");
      assertThatThrownBy(() ->
              owner
                  .createStatement()
                  .executeUpdate(
                      "DELETE FROM psc.testing_procedure WHERE pack_version_id = '"
                          + installed.versionId()
                          + "'"))
          .hasMessageContaining("immutable");
    }
  }

  /** Review 1.4 L6: entries removed from the register file become blocked. */
  @Test
  void syncingTheRegisterBlocksRemovedEntries() throws Exception {
    Path partial = artifacts.resolve("register.json");
    java.nio.file.Files.writeString(
        partial,
        "{\"entries\":[{\"registerEntryId\":\"SRC-SDS-1\",\"standardId\":\"SDS\",\"name\":\"S\",\"status\":\"available\"}]}");
    operator.syncSources(partial, "email:ops.alice@ops.example.test");
    assertThat(
            Fixtures.text(
                "SELECT status FROM psc.standard_source WHERE register_entry_id = 'SRC-SDS-2'"))
        .isEqualTo("blocked");
    operator.syncSources(
        PackFixtures.REPO.resolve("compliance-packs/source-register.json"),
        "email:ops.alice@ops.example.test");
    assertThat(
            Fixtures.text(
                "SELECT status FROM psc.standard_source WHERE register_entry_id = 'SRC-SDS-2'"))
        .isEqualTo("available");
  }

  private static String state(String packId, String version) {
    return Fixtures.count(
                "SELECT count(*) FROM psc.pack_version WHERE pack_id = ? AND pack_version = ? AND state = 'published'",
                packId,
                version)
            == 1
        ? "published"
        : Fixtures.text(
            "SELECT state FROM psc.pack_version WHERE pack_id = ? AND pack_version = ?",
            packId,
            version);
  }
}
