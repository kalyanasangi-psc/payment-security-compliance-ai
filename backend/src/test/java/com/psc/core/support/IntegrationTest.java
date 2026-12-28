package com.psc.core.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Base for tests that need the full application with PostgreSQL and the mock OIDC provider. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class IntegrationTest {

  /** The workforce subject IaC would configure for the one-time bootstrap (tests only). */
  public static final String ADMIN_BOOTSTRAP_SUBJECT = "bootstrap-admin";

  // Synthetic local-only credentials created by db/init/00-roles.sql.
  public static final String APP_PASSWORD = "psc_app_local_only";
  public static final String OWNER_PASSWORD = "psc_owner_local_only";
  public static final String ADMIN_PASSWORD = "psc_admin_local_only";
  public static final String EVENTS_PASSWORD = "psc_events_local_only";

  /** Artifact directory and trusted-keys file for the admin listener's pack operations. */
  public static final java.nio.file.Path ADMIN_PACKS = adminPacks();

  /**
   * Folder of the cleaned evidence files. It is here and not in the test that uses it: a setting of
   * its own would start one more Core, and all of them share the connections of one database.
   */
  public static final java.nio.file.Path CLEANED_FILES = cleanedFiles();

  private static java.nio.file.Path cleanedFiles() {
    try {
      return java.nio.file.Files.createTempDirectory("psc-cleaned-files");
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static java.nio.file.Path adminPacks() {
    try {
      java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("psc-admin-packs");
      // The trust store Core verifies stored packs against: the shared test signing key.
      java.nio.file.Files.writeString(
          dir.resolve("trusted-keys.json"),
          "{\"keys\":[{\"keyId\":\""
              + PackFixtures.KEY_ID
              + "\",\"publicKey\":\""
              + com.psc.pack.crypto.P256.encodePublic(PackFixtures.SHARED_KEY.getPublic())
              + "\"}]}");
      return dir;
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("PSC_DB_URL", Containers::jdbcUrl);
    registry.add("PSC_DB_APP_PASSWORD", () -> APP_PASSWORD);
    registry.add("PSC_DB_OWNER_PASSWORD", () -> OWNER_PASSWORD);
    registry.add("PSC_OIDC_CLIENT_ID", () -> "psc-core-test");
    registry.add("PSC_OIDC_CLIENT_SECRET", () -> "test-only-not-a-secret");
    registry.add("PSC_OIDC_ISSUER_URI", Containers::issuer);
    registry.add("PSC_WORKFORCE_CLIENT_ID", () -> "psc-admin-test");
    registry.add("PSC_WORKFORCE_CLIENT_SECRET", () -> "test-only-not-a-secret");
    registry.add("PSC_WORKFORCE_ISSUER_URI", Containers::workforceIssuer);
    registry.add("PSC_DB_ADMIN_PASSWORD", () -> ADMIN_PASSWORD);
    registry.add("PSC_DB_EVENTS_PASSWORD", () -> EVENTS_PASSWORD);
    registry.add("psc.admin.port", () -> "0");
    registry.add("psc.evidence.local-content.directory", CLEANED_FILES::toString);
    registry.add("psc.packs.artifact-dir", () -> ADMIN_PACKS.toString());
    registry.add(
        "psc.packs.trusted-keys", () -> ADMIN_PACKS.resolve("trusted-keys.json").toString());
    registry.add(
        "psc.packs.source-register",
        () -> PackFixtures.REPO.resolve("compliance-packs/source-register.json").toString());
    registry.add("psc.crypto.mode", () -> "local-dev");
    registry.add("psc.identity.idp-resolution", () -> "issuer-claim");
    registry.add("PSC_WEBAUTHN_RP_ID", () -> Passkey.RP_ID);
    registry.add("PSC_WEBAUTHN_ORIGINS", () -> Passkey.ORIGIN);
    registry.add("PSC_ADMIN_WEBAUTHN_ORIGINS", () -> Passkey.ADMIN_ORIGIN);
    registry.add("psc.admin.bootstrap-subject", () -> ADMIN_BOOTSTRAP_SUBJECT);
  }
}
