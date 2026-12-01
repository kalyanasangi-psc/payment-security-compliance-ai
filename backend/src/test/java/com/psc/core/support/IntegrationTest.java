package com.psc.core.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Base for tests that need the full application with PostgreSQL and the mock OIDC provider. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class IntegrationTest {

  // Synthetic local-only credentials created by db/init/00-roles.sql.
  public static final String APP_PASSWORD = "psc_app_local_only";
  public static final String OWNER_PASSWORD = "psc_owner_local_only";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("PSC_DB_URL", Containers::jdbcUrl);
    registry.add("PSC_DB_APP_PASSWORD", () -> APP_PASSWORD);
    registry.add("PSC_DB_OWNER_PASSWORD", () -> OWNER_PASSWORD);
    registry.add("PSC_OIDC_CLIENT_ID", () -> "psc-core-test");
    registry.add("PSC_OIDC_CLIENT_SECRET", () -> "test-only-not-a-secret");
    registry.add("PSC_OIDC_ISSUER_URI", Containers::issuer);
    registry.add("psc.crypto.mode", () -> "local-dev");
    registry.add("psc.identity.idp-resolution", () -> "issuer-claim");
    registry.add("PSC_WEBAUTHN_RP_ID", () -> Passkey.RP_ID);
    registry.add("PSC_WEBAUTHN_ORIGINS", () -> Passkey.ORIGIN);
  }
}
