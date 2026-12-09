package com.psc.core.packregistry.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.audit.AuditLog;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.internal.persistence.PackIntegrityQueries;
import com.psc.core.shared.web.ApiException;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.PackFixtures;
import com.psc.pack.bundle.Ed25519;
import com.psc.pack.validate.PackContent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-verification of stored pack versions before use (ADR-0033 amendment 2, review 1.3c M6
 * follow-up): content changed in the database, however it got there, is never served.
 */
class PackIntegrityTest extends IntegrationTest {

  @Autowired private PackCatalogue catalogue;
  @Autowired private PackIntegrityQueries queries;
  @Autowired private AuditLog audit;
  @Autowired private TransactionTemplate transactions;

  @TempDir Path artifacts;

  private PackFixtures packs;
  private UUID versionId;
  private String packId;

  @BeforeEach
  void setUp() throws Exception {
    packs = new PackFixtures(artifacts);
    PackOperator operator = packs.operator();
    operator.syncSources(
        PackFixtures.REPO.resolve("compliance-packs/source-register.json"),
        "email:ops.alice@ops.example.test");
    PackContent pack = PackFixtures.unique("sds-1", UUID.randomUUID().toString().substring(0, 8));
    packId = pack.packId();
    versionId =
        operator
            .install(
                pack.packId(),
                pack.packVersion(),
                packs.stage(pack),
                "email:ops.alice@ops.example.test")
            .versionId();
  }

  private <T> T inTx(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  private void assertRefused() {
    assertThatThrownBy(() -> inTx(() -> catalogue.version(versionId)))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("integrity");
    assertThatThrownBy(() -> inTx(() -> catalogue.published(packId)))
        .isInstanceOf(ApiException.class);
  }

  /** Changes a stored row as a superuser (immutability triggers disabled for the change). */
  private static void tamper(String table, String sql, Object... args) {
    Fixtures.exec("ALTER TABLE psc." + table + " DISABLE TRIGGER USER");
    try {
      Fixtures.exec(sql, args);
    } finally {
      Fixtures.exec("ALTER TABLE psc." + table + " ENABLE TRIGGER USER");
    }
  }

  @Test
  void anUntouchedVersionIsServed() {
    assertThat(inTx(() -> catalogue.version(versionId))).isPresent();
    assertThat(inTx(() -> catalogue.published(packId))).isPresent();
  }

  @Test
  void aChangedFileIsRefusedAndAudited() {
    assertThat(inTx(() -> catalogue.version(versionId))).isPresent();
    tamper(
        "pack_artefact",
        "UPDATE psc.pack_artefact SET content = jsonb_set(content, '{tampered}', 'true')"
            + " WHERE pack_version_id = ? AND path = 'catalogue.json'",
        versionId);
    // A fresh verifier: the bean has cached the earlier success (versions are immutable).
    PackIntegrity fresh =
        new PackIntegrity(
            queries, audit, ADMIN_PACKS.resolve("trusted-keys.json").toString(), Clock.systemUTC());
    assertThatThrownBy(() ->
            inTx(() -> {
              fresh.require(versionId);
              return null;
            }))
        .isInstanceOf(ApiException.class);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'packIntegrityFailed'"
                    + " AND details ->> 'packVersionId' = ?",
                versionId.toString()))
        .isEqualTo(1);
  }

  @Test
  void aChangedRequirementRowIsRefused() {
    tamper(
        "requirement",
        "UPDATE psc.requirement SET assessable = NOT assessable WHERE pack_version_id = ?"
            + " AND ordinal = 0",
        versionId);
    assertRefused();
  }

  @Test
  void aChangedRuleDefinitionIsRefused() {
    tamper(
        "rule_version",
        "UPDATE psc.rule_version SET definition = jsonb_set(definition, '{tampered}', 'true')"
            + " WHERE pack_version_id = ?",
        versionId);
    assertRefused();
  }

  @Test
  void aSignatureFromAnotherKeyIsRefused() {
    String other =
        Ed25519.signer(PackFixtures.KEY_ID, Ed25519.generate().getPrivate())
            .sign(
                Fixtures.text("SELECT bundle_sha256 FROM psc.pack_version WHERE id = ?", versionId))
            .signature();
    tamper(
        "pack_version", "UPDATE psc.pack_version SET signature = ? WHERE id = ?", other, versionId);
    assertRefused();
  }

  @Test
  void aVersionFromAKeyNoLongerTrustedIsRefused() throws Exception {
    Path keys = artifacts.resolve("other-trusted-keys.json");
    Files.writeString(
        keys,
        "{\"keys\":[{\"keyId\":\""
            + PackFixtures.KEY_ID
            + "\",\"publicKey\":\""
            + Ed25519.encodePublic(Ed25519.generate().getPublic())
            + "\"}]}");
    PackIntegrity rotated = new PackIntegrity(queries, audit, keys.toString(), Clock.systemUTC());
    assertThatThrownBy(() ->
            inTx(() -> {
              rotated.require(versionId);
              return null;
            }))
        .isInstanceOf(ApiException.class);
  }
}
