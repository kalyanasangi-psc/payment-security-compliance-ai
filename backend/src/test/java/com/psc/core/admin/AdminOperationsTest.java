package com.psc.core.admin;

import static com.psc.core.support.Operators.decide;
import static com.psc.core.support.Operators.stepUpPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.support.Browser;
import com.psc.core.support.Containers;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Operators;
import com.psc.core.support.Operators.Operator;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.pack.crypto.P256;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Two-person admin operations on the admin listener (ADR-0034 §4–7). */
class AdminOperationsTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private AdminListener admin;

  private static final String BOOTSTRAP_SUBJECT = IntegrationTest.ADMIN_BOOTSTRAP_SUBJECT;

  private PackFixtures packs;
  private String suffix;

  @BeforeEach
  void setUp() throws Exception {
    packs = new PackFixtures(ADMIN_PACKS);
    Files.writeString(
        ADMIN_PACKS.resolve("trusted-keys.json"),
        Passkey.json()
            .writeValueAsString(
                Map.of(
                    "keys",
                    List.of(
                        Map.of(
                            "keyId",
                            PackFixtures.KEY_ID,
                            "publicKey",
                            P256.encodePublic(packs.trustedKey().getPublic()))))));
    suffix = UUID.randomUUID().toString().substring(0, 8);
  }

  private int adminPort() {
    return admin.port();
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  private static String requestId(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
    return Json.read(response.body()).path("reviewId").asString();
  }

  private void sync(Operator op) {
    HttpResponse<String> synced =
        stepUpPost(
            op,
            "/api/v1/admin/source-register/sync",
            "adminSyncSourceRegister",
            "source_register",
            "sync",
            "{}");
    assertThat(synced.statusCode()).as(synced.body()).isEqualTo(200);
  }

  private HttpResponse<String> requestInstall(Operator op, PackContent pack, String sha) {
    String body =
        "{\"packId\":\""
            + pack.packId()
            + "\",\"packVersion\":\""
            + pack.packVersion()
            + "\",\"bundleSha256\":\""
            + sha
            + "\"}";
    return stepUpPost(
        op,
        "/api/v1/admin/packs/install-requests",
        "adminRequestPackInstall",
        "admin_request",
        "new",
        body);
  }

  @Test
  void packInstallNeedsTwoDifferentPackOperators() {
    Operator a = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator b = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator tenantOp = Operators.signIn(adminPort(), Operators.TENANT_OPERATORS);
    sync(a);
    PackContent pack = PackFixtures.unique("sds-2", suffix);
    String sha = packs.stage(pack);
    // A tampered digest is refused at request time.
    HttpResponse<String> tampered = requestInstall(a, pack, "0".repeat(64));
    assertThat(tampered.statusCode()).isEqualTo(422);
    assertThat(code(tampered)).isEqualTo("DIGEST_MISMATCH");
    String request = requestId(requestInstall(a, pack, sha));
    assertThat(code(decide(a, request, "approve"))).isEqualTo("SOD_VIOLATION");
    assertThat(code(decide(tenantOp, request, "approve"))).isEqualTo("FORBIDDEN");
    HttpResponse<String> approved = decide(b, request, "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
    JsonNode decided = Json.read(approved.body());
    assertThat(decided.path("status").asString()).as(decided.toString()).isEqualTo("approved");
    assertThat(decided.path("decidedBy").asString()).isEqualTo(b.id().toString());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.pack_version WHERE pack_id = ? AND state = 'published'",
                pack.packId()))
        .isEqualTo(1);
    // The audit names both operators; the request cannot be decided again.
    assertThat(
            Fixtures.text(
                "SELECT details ->> 'operator' FROM psc.platform_audit_event"
                    + " WHERE action = 'installPack' AND outcome = 'success'"
                    + " AND (details ->> 'dryRun') IS NULL AND details ->> 'packId' = ?",
                pack.packId()))
        .contains(a.email())
        .contains(b.email());
    assertThat(
            Fixtures.text(
                "SELECT installed_by FROM psc.pack_version WHERE pack_id = ?", pack.packId()))
        .isEqualTo(a.id() + "," + b.id());
    assertThat(decide(b, request, "approve").statusCode()).isEqualTo(409);
  }

  @Test
  void packAuthorsAndApproversCanNeitherRequestNorApprove() {
    // The pack's principals are e-mails (review 1.3c M5): operators match them by verified e-mail.
    Operator author =
        Operators.signInWithEmail(
            adminPort(),
            "author-" + suffix,
            "synthetic-author@packs.example.test",
            true,
            Operators.PACK_OPERATORS);
    Operator a = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator approver =
        Operators.signInWithEmail(
            adminPort(),
            "approver-" + suffix,
            "reviewer-c@packs.example.test",
            true,
            Operators.PACK_OPERATORS);
    sync(a);
    PackContent pack = PackFixtures.unique("sds-2", suffix);
    String sha = packs.stage(pack);
    assertThat(code(requestInstall(author, pack, sha))).isEqualTo("SOD_VIOLATION");
    String request = requestId(requestInstall(a, pack, sha));
    JsonNode failed = Json.read(decide(approver, request, "approve").body());
    assertThat(failed.path("status").asString()).isEqualTo("failed");
    assertThat(failed.path("result").path("code").asString()).isEqualTo("SOD_VIOLATION");
    // Without a verified e-mail an operator cannot be compared with the principals: refused,
    // both as requester and as approver (fail closed).
    Operator unverified =
        Operators.signInWithEmail(
            adminPort(),
            "unverified-" + suffix,
            "reviewer-c@packs.example.test",
            false,
            Operators.PACK_OPERATORS);
    assertThat(code(requestInstall(unverified, pack, sha))).isEqualTo("SOD_UNVERIFIABLE");
    String second = requestId(requestInstall(a, pack, sha));
    JsonNode unverifiable = Json.read(decide(unverified, second, "approve").body());
    assertThat(unverifiable.path("result").path("code").asString()).isEqualTo("SOD_UNVERIFIABLE");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.pack_version WHERE pack_id = ?", pack.packId()))
        .isZero();
  }

  @Test
  void expiredRequestsCannotBeDecided() throws Exception {
    Operator a = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator b = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    sync(a);
    PackContent pack = PackFixtures.unique("sds-2", suffix);
    String request = requestId(requestInstall(a, pack, packs.stage(pack)));
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("ALTER TABLE psc.admin_request DISABLE TRIGGER admin_request_change");
      s.execute(
          "UPDATE psc.admin_request SET expires_at = now() - interval '1 minute' WHERE id = '"
              + request
              + "'");
      s.execute("ALTER TABLE psc.admin_request ENABLE TRIGGER admin_request_change");
    }
    HttpResponse<String> late = decide(b, request, "approve");
    assertThat(late.statusCode()).isEqualTo(409);
    assertThat(code(late)).isEqualTo("REQUEST_EXPIRED");
  }

  @Test
  void tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator() throws Exception {
    Operator t1 = Operators.signIn(adminPort(), Operators.TENANT_OPERATORS);
    Operator t2 = Operators.signIn(adminPort(), Operators.TENANT_OPERATORS);
    Operator p1 = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    String idpKey = "idp-" + suffix;
    String adminEmail = "first-admin-" + suffix + "@prov-" + suffix + ".test";
    String body =
        Passkey.json()
            .writeValueAsString(
                Map.of(
                    "name",
                    "Provisioned " + suffix,
                    "geography",
                    "eu",
                    "idp",
                    Map.of("issuer", Containers.issuer(), "idpKey", idpKey),
                    "verifiedDomains",
                    List.of("prov-" + suffix + ".test"),
                    "domainEvidence",
                    "DNS TXT record checked by the operator",
                    "firstAdminEmail",
                    adminEmail));
    // The workforce IdP can never be a tenant IdP.
    String workforceBody = body.replace(Containers.issuer(), Containers.workforceIssuer());
    assertThat(
            code(
                stepUpPost(
                    t1,
                    "/api/v1/admin/tenants",
                    "adminProvisionTenant",
                    "admin_request",
                    "new",
                    workforceBody)))
        .isEqualTo("WORKFORCE_ISSUER_NOT_ALLOWED");
    String request =
        requestId(
            stepUpPost(
                t1, "/api/v1/admin/tenants", "adminProvisionTenant", "admin_request", "new", body));
    assertThat(code(decide(p1, request, "approve"))).isEqualTo("FORBIDDEN");
    JsonNode done = Json.read(decide(t2, request, "approve").body());
    assertThat(done.path("status").asString()).as(done.toString()).isEqualTo("approved");
    String tenantId = done.path("result").path("tenantId").asString();
    // The first administrator signs in on the customer listener and holds org_admin.
    Browser first = new Browser(port);
    String claims =
        Passkey.json()
            .writeValueAsString(
                Map.of(
                    "email",
                    adminEmail,
                    "email_verified",
                    true,
                    "idp",
                    idpKey,
                    "auth_time",
                    Instant.now().getEpochSecond()));
    HttpResponse<String> signedIn = first.login("first-" + suffix, claims);
    assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(302);
    assertThat(first.get("/api/v1/organizations").statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ?::uuid"
                    + " AND action = 'provisionTenant'",
                tenantId))
        .isEqualTo(1);
    // A pack entitlement by a pack operator makes the pack visible to the tenant.
    sync(p1);
    Operator p2 = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    PackContent pack = PackFixtures.unique("sds-1", suffix);
    decide(p2, requestId(requestInstall(p1, pack, packs.stage(pack))), "approve");
    String entitle = "{\"tenantId\":\"" + tenantId + "\"}";
    HttpResponse<String> entitled =
        stepUpPost(
            p1,
            "/api/v1/admin/packs/" + pack.packId() + "/entitlements",
            "adminEntitlePack",
            "pack",
            pack.packId(),
            entitle);
    assertThat(entitled.statusCode()).as(entitled.body()).isEqualTo(201);
    assertThat(first.get("/api/v1/packs").body()).contains(pack.packId());
    // A verified domain belongs to one IdP; the first administrator uses a verified domain.
    String clash =
        body.replace(idpKey, idpKey + "-b").replace("Provisioned " + suffix, "Clash " + suffix);
    assertThat(
            code(
                stepUpPost(
                    t1,
                    "/api/v1/admin/tenants",
                    "adminProvisionTenant",
                    "admin_request",
                    "new",
                    clash)))
        .isEqualTo("DOMAIN_IN_USE");
    String outside =
        body.replace(idpKey, idpKey + "-c")
            .replace(adminEmail, "someone@elsewhere-" + suffix + ".test")
            .replace("\"prov-" + suffix + ".test\"", "\"other-" + suffix + ".test\"");
    assertThat(
            code(
                stepUpPost(
                    t1,
                    "/api/v1/admin/tenants",
                    "adminProvisionTenant",
                    "admin_request",
                    "new",
                    outside)))
        .isEqualTo("FIRST_ADMIN_DOMAIN");
    // The admin role writes tenant data only through the provisioning functions (M3), and the
    // database refuses a second claim of a verified domain even on that path (M4).
    Fixtures.Tenant other = Fixtures.tenant("clash", "clash-" + suffix + ".test");
    try (Connection c =
            java.sql.DriverManager.getConnection(
                Containers.jdbcUrl(), "psc_admin", ADMIN_PASSWORD);
        Statement s = c.createStatement()) {
      for (String sql :
          List.of(
              "UPDATE psc.identity_provider SET verified_domains = '{}' WHERE id = '"
                  + other.idpId()
                  + "'",
              "INSERT INTO psc.invitation (id, tenant_id, identity_provider_id, email, kind, roles,"
                  + " expires_at) VALUES (gen_random_uuid(), '"
                  + other.id()
                  + "', '"
                  + other.idpId()
                  + "', 'x@clash.test', 'member', ARRAY['org_admin'], now())")) {
        assertThatThrownBy(() -> s.execute(sql)).as(sql).hasMessageContaining("permission denied");
      }
      String forged = UUID.randomUUID().toString();
      s.execute(
          "INSERT INTO psc.admin_request (id, kind, payload, payload_sha256, requested_by,"
              + " idem_key) VALUES ('"
              + forged
              + "', 'idp_domains_change', jsonb_build_object('tenantId', '"
              + other.id()
              + "', 'idpKey', '"
              + other.idpKey()
              + "', 'verifiedDomains', jsonb_build_array('prov-"
              + suffix
              + ".test')), repeat('a', 64), '"
              + t1.id()
              + "', gen_random_uuid())");
      assertThatThrownBy(() ->
              s.execute(
                  "SELECT psc.admin_change_idp_domains('"
                      + forged
                      + "', '"
                      + t2.id()
                      + "', 'x', 'none')"))
          .hasMessageContaining("verified_domain_in_use");
      // Not for a decider who is not an active operator with the role and a key (N-M2).
      assertThatThrownBy(() ->
              s.execute(
                  "SELECT psc.admin_change_idp_domains('"
                      + forged
                      + "', '"
                      + UUID.randomUUID()
                      + "', 'x', 'none')"))
          .hasMessageContaining("admin_operator_not_allowed");
      // Not for the requester, and not without a pending request of that kind.
      assertThatThrownBy(() ->
              s.execute(
                  "SELECT psc.admin_change_idp_domains('"
                      + forged
                      + "', '"
                      + t1.id()
                      + "', 'x', 'none')"))
          .hasMessageContaining("admin_request_not_pending");
      assertThatThrownBy(() ->
              s.execute(
                  "SELECT psc.admin_provision_tenant('"
                      + forged
                      + "', '"
                      + t2.id()
                      + "', 'x', 'none')"))
          .hasMessageContaining("admin_request_not_pending");
    }
    // Changing the IdP's verified domains is two-person as well.
    String domains =
        "{\"idpKey\":\""
            + idpKey
            + "\",\"verifiedDomains\":[\"new-"
            + suffix
            + ".test\"],\"domainEvidence\":\"DNS TXT record checked again\"}";
    String change =
        requestId(
            stepUpPost(
                t1,
                "/api/v1/admin/tenants/" + tenantId + "/idp-domains",
                "adminRequestIdpDomainsChange",
                "tenant",
                tenantId,
                domains));
    assertThat(code(decide(t1, change, "approve"))).isEqualTo("SOD_VIOLATION");
    assertThat(
            Fixtures.text(
                "SELECT array_to_string(verified_domains, ',') FROM psc.identity_provider"
                    + " WHERE idp_key = ?",
                idpKey))
        .isEqualTo("prov-" + suffix + ".test");
    assertThat(decide(t2, change, "approve").statusCode()).isEqualTo(200);
    assertThat(
            Fixtures.text(
                "SELECT array_to_string(verified_domains, ',') FROM psc.identity_provider"
                    + " WHERE idp_key = ?",
                idpKey))
        .isEqualTo("new-" + suffix + ".test");
  }

  @Test
  void advisoryAndWithdrawalOfAnInstalledVersion() throws Exception {
    Operator a = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator b = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    sync(a);
    PackContent pack = PackFixtures.unique("sds-2", suffix);
    String install = requestId(requestInstall(a, pack, packs.stage(pack)));
    assertThat(decide(b, install, "approve").statusCode()).isEqualTo(200);
    String version = pack.packId() + "@" + pack.packVersion();
    String versionPath = "/api/v1/admin/packs/" + pack.packId() + "/versions/" + pack.packVersion();
    // Only versions under advisory can be withdrawn.
    String reason = "{\"reason\":\"Superseded after expert review\"}";
    HttpResponse<String> early =
        stepUpPost(
            a,
            versionPath + "/withdraw-requests",
            "adminRequestPackWithdrawal",
            "pack_version",
            version,
            reason);
    assertThat(early.statusCode()).as(early.body()).isEqualTo(422);
    assertThat(code(early)).isEqualTo("NOT_WITHDRAWABLE");
    HttpResponse<String> advisory =
        stepUpPost(
            a,
            versionPath + "/advisories",
            "adminRaisePackAdvisory",
            "pack_version",
            version,
            "{\"severity\":\"high\",\"description\":\"Synthetic advisory\"}");
    assertThat(advisory.statusCode()).as(advisory.body()).isEqualTo(201);
    // The pack's author cannot even request the withdrawal (review M5, L-3).
    Operator author =
        Operators.signInWithEmail(
            adminPort(),
            "author-w-" + suffix,
            "synthetic-author@packs.example.test",
            true,
            Operators.PACK_OPERATORS);
    assertThat(
            code(
                stepUpPost(
                    author,
                    versionPath + "/withdraw-requests",
                    "adminRequestPackWithdrawal",
                    "pack_version",
                    version,
                    reason)))
        .isEqualTo("SOD_VIOLATION");
    String withdraw =
        requestId(
            stepUpPost(
                a,
                versionPath + "/withdraw-requests",
                "adminRequestPackWithdrawal",
                "pack_version",
                version,
                reason));
    assertThat(code(decide(a, withdraw, "approve"))).isEqualTo("SOD_VIOLATION");
    assertThat(decide(b, withdraw, "approve").statusCode()).isEqualTo(200);
    assertThat(Fixtures.text("SELECT state FROM psc.pack_version WHERE pack_id = ?", pack.packId()))
        .isEqualTo("withdrawn");
    // Decided requests never change, not even for the table owner.
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.execute(
                  "UPDATE psc.admin_request SET rationale = 'changed' WHERE id = '"
                      + withdraw
                      + "'"))
          .hasMessageContaining("admin_request_closed");
    }
  }

  @Test
  void nothingOperatorsTypeKeepsCardDataOrSecrets() throws Exception {
    Operator all =
        Operators.signIn(
            adminPort(),
            Operators.PACK_OPERATORS,
            Operators.TENANT_OPERATORS,
            Operators.PLATFORM_ADMINS);
    Operator pending =
        Operators.signInPending(adminPort(), "pending-" + suffix, Operators.PACK_OPERATORS);
    String card = "4111 1111 " + "1111 1111";
    String password = "Winter" + suffix + "2027!";
    for (String text : List.of("Seen " + card, "The password is " + password)) {
      Map<String, Object> tenant = new java.util.LinkedHashMap<>();
      tenant.put("name", "Company");
      tenant.put("geography", "eu");
      tenant.put("idp", Map.of("issuer", Containers.issuer(), "idpKey", "text-" + suffix));
      tenant.put("verifiedDomains", List.of("text-" + suffix + ".test"));
      tenant.put("domainEvidence", "DNS TXT record");
      tenant.put("firstAdminEmail", "first@text-" + suffix + ".test");
      for (String field : List.of("name", "domainEvidence")) {
        Map<String, Object> changed = new java.util.LinkedHashMap<>(tenant);
        changed.put(field, text);
        notKept(
            stepUpPost(
                all,
                "/api/v1/admin/tenants",
                "adminProvisionTenant",
                "admin_request",
                "new",
                json(changed)));
      }
      String id = UUID.randomUUID().toString();
      notKept(
          stepUpPost(
              all,
              "/api/v1/admin/tenants/" + id + "/idp-domains",
              "adminRequestIdpDomainsChange",
              "tenant",
              id,
              json(
                  Map.of(
                      "idpKey",
                      "x",
                      "verifiedDomains",
                      List.of("new-" + suffix + ".test"),
                      "domainEvidence",
                      text))));
      notKept(
          stepUpPost(
              all,
              "/api/v1/admin/operators/" + pending.id() + "/credential-resets",
              "adminRequestOperatorCredentialReset",
              "platform_operator",
              pending.id().toString(),
              json(Map.of("reason", text))));
      notKept(
          stepUpPost(
              pending,
              "/api/v1/admin/me/activation-requests",
              "adminRequestActivation",
              "platform_operator",
              pending.id().toString(),
              json(Map.of("reason", text))));
      notKept(
          stepUpPost(
              all,
              "/api/v1/admin/requests/" + id + "/decision",
              "adminDecideRequest",
              "admin_request",
              id,
              json(Map.of("decision", "reject", "rationale", text))));
      for (String action : List.of("withdraw-requests", "advisories")) {
        notKept(
            stepUpPost(
                all,
                "/api/v1/admin/packs/some-pack/versions/1.0.0/" + action,
                "advisories".equals(action)
                    ? "adminRaisePackAdvisory"
                    : "adminRequestPackWithdrawal",
                "pack_version",
                "some-pack@1.0.0",
                "advisories".equals(action)
                    ? json(Map.of("severity", "high", "description", text))
                    : json(Map.of("reason", text))));
      }
      String person = UUID.randomUUID().toString();
      for (String field : List.of("qualification", "evidenceNote")) {
        Map<String, Object> changed = new java.util.LinkedHashMap<>();
        changed.put("userId", person);
        changed.put("packId", "some-pack");
        changed.put("qualification", "Sample qualified assessor");
        changed.put("sample", true);
        changed.put("verifiedUntil", java.time.LocalDate.now().plusDays(90).toString());
        changed.put("evidenceNote", "Invented for this test");
        changed.put(field, text);
        notKept(
            stepUpPost(
                all,
                "/api/v1/admin/assessor-verifications",
                "adminRecordAssessorVerification",
                "app_user",
                person,
                json(changed)));
      }
      notKept(
          stepUpPost(
              all,
              "/api/v1/admin/assessor-verifications/" + id + "/withdrawal",
              "adminWithdrawAssessorVerification",
              "assessor_qualification",
              id,
              json(Map.of("reason", text))));
      notKept(
          all.browser()
              .post(
                  "/api/v1/admin/me/webauthn/credentials",
                  json(
                      Map.of("registrationId", id, "label", text, "credential", Map.of("id", "x"))),
                  Map.of()));
    }
    String number = "41111111" + "11111111";
    Map<String, Object> company = new java.util.LinkedHashMap<>();
    company.put("name", "Company");
    company.put("geography", "eu");
    company.put("idp", Map.of("issuer", Containers.issuer(), "idpKey", "form-" + suffix));
    company.put("verifiedDomains", List.of("form-" + suffix + ".test"));
    company.put("domainEvidence", "DNS TXT record");
    company.put("firstAdminEmail", "first@form-" + suffix + ".test");
    Map<String, Object> wrong = new java.util.LinkedHashMap<>();
    wrong.put("verifiedDomains", List.of(number + ".example.com"));
    wrong.put("firstAdminEmail", number + "@form-" + suffix + ".test");
    for (var one : wrong.entrySet()) {
      Map<String, Object> changed = new java.util.LinkedHashMap<>(company);
      changed.put(one.getKey(), one.getValue());
      notKept(provision(all, changed));
    }
    for (Map<String, String> idp :
        List.of(
            Map.of("issuer", Containers.issuer(), "idpKey", number),
            Map.of("issuer", "https://idp.example.test/" + number, "idpKey", "x"))) {
      Map<String, Object> changed = new java.util.LinkedHashMap<>(company);
      changed.put("idp", idp);
      notKept(provision(all, changed));
    }
    String tenantId = UUID.randomUUID().toString();
    for (Map<String, Object> change :
        List.<Map<String, Object>>of(
            Map.of(
                "idpKey",
                number,
                "verifiedDomains",
                List.of("a.test"),
                "domainEvidence",
                "DNS record"),
            Map.of(
                "idpKey",
                "x",
                "verifiedDomains",
                List.of(number + ".test"),
                "domainEvidence",
                "DNS record"))) {
      notKept(
          stepUpPost(
              all,
              "/api/v1/admin/tenants/" + tenantId + "/idp-domains",
              "adminRequestIdpDomainsChange",
              "tenant",
              tenantId,
              json(change)));
    }
    notKept(
        stepUpPost(
            all,
            "/api/v1/admin/packs/some-pack/versions/1.0.0/advisories",
            "adminRaisePackAdvisory",
            "pack_version",
            "some-pack@1.0.0",
            json(
                Map.of(
                    "severity",
                    "high",
                    "description",
                    "Wrong rule",
                    "affectedRequirementIds",
                    List.of("SDS-1.1", number)))));
    for (List<String> subject : List.of(List.of("tenant", number), List.of(number, "new"))) {
      notKept(
          all.browser()
              .post(
                  "/api/v1/admin/me/step-up-challenges",
                  json(
                      Map.of(
                          "action",
                          "adminProvisionTenant",
                          "resourceType",
                          subject.get(0),
                          "resourceId",
                          subject.get(1),
                          "resourceDigest",
                          "0".repeat(64))),
                  Map.of()));
    }
    for (String table : List.of("platform_audit_event", "admin_request", "pack_advisory")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc."
                      + table
                      + " t WHERE t::text LIKE '%Seen 4111%' OR t::text LIKE '%4111111111111111%' OR t::text LIKE ?",
                  "%" + password + "%"))
          .as(table)
          .isZero();
    }
  }

  private HttpResponse<String> provision(Operator by, Map<String, Object> company) {
    return stepUpPost(
        by, "/api/v1/admin/tenants", "adminProvisionTenant", "admin_request", "new", json(company));
  }

  private static String json(Map<String, ?> body) {
    return Passkey.json().writeValueAsString(body);
  }

  private static void notKept(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(code(response)).isIn("PROHIBITED_CONTENT", "TEXT_PROHIBITED_DATA");
    assertThat(response.body()).doesNotContain("4111").doesNotContain("Winter");
  }

  @Test
  void anOperatorsKeysAreResetOnlyByTwoOtherPlatformAdmins() {
    Operator target = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    Operator p1 = Operators.signIn(adminPort(), Operators.PLATFORM_ADMINS);
    Operator p2 = Operators.signIn(adminPort(), Operators.PLATFORM_ADMINS);
    String path = "/api/v1/admin/operators/" + target.id() + "/credential-resets";
    String body = "{\"reason\":\"Lost security key reported by phone\"}";
    String request =
        requestId(
            stepUpPost(
                p1,
                path,
                "adminRequestOperatorCredentialReset",
                "platform_operator",
                target.id().toString(),
                body));
    assertThat(code(decide(p1, request, "approve"))).isEqualTo("SOD_VIOLATION");
    assertThat(decide(p2, request, "approve").statusCode()).isEqualTo(200);
    // Keys revoked, the operator pending again and its admin sessions ended (H1, L2).
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.operator_webauthn_credential"
                    + " WHERE operator_id = ? AND status = 'active'",
                target.id()))
        .isZero();
    assertThat(Fixtures.text("SELECT status FROM psc.platform_operator WHERE id = ?", target.id()))
        .isEqualTo("pending");
    assertThat(target.browser().get("/api/v1/admin/me").statusCode()).isEqualTo(401);
    // Self-reset requests are refused.
    String self = "/api/v1/admin/operators/" + p1.id() + "/credential-resets";
    assertThat(
            code(
                stepUpPost(
                    p1,
                    self,
                    "adminRequestOperatorCredentialReset",
                    "platform_operator",
                    p1.id().toString(),
                    body)))
        .isEqualTo("SOD_VIOLATION");
  }

  @Test
  void aNewOperatorActsOnlyAfterAnotherPlatformAdminActivatesIt() {
    Operator fresh =
        Operators.signInPending(
            adminPort(), "new-" + suffix, Operators.PACK_OPERATORS, Operators.PLATFORM_ADMINS);
    Operator tenantOp = Operators.signIn(adminPort(), Operators.TENANT_OPERATORS);
    Operator admin = Operators.signIn(adminPort(), Operators.PLATFORM_ADMINS);
    assertThat(Json.read(fresh.browser().get("/api/v1/admin/me").body()).path("status").asString())
        .isEqualTo("pending");
    // A pending operator can do nothing but enrol and ask for activation.
    assertThat(code(fresh.browser().get("/api/v1/admin/requests")))
        .isEqualTo("OPERATOR_NOT_ACTIVE");
    assertThat(code(fresh.browser().post("/api/v1/admin/source-register/sync", "{}", Map.of())))
        .isEqualTo("OPERATOR_NOT_ACTIVE");
    String reason = "{\"reason\":\"Joined the pack operations team\"}";
    String request =
        requestId(
            stepUpPost(
                fresh,
                "/api/v1/admin/me/activation-requests",
                "adminRequestActivation",
                "platform_operator",
                fresh.id().toString(),
                reason));
    // Not by itself (even holding platform_admin), not by a tenant operator.
    assertThat(
            code(
                fresh
                    .browser()
                    .post(
                        "/api/v1/admin/requests/" + request + "/decision",
                        "{\"decision\":\"approve\",\"rationale\":\"Checked\"}",
                        Map.of())))
        .isEqualTo("OPERATOR_NOT_ACTIVE");
    assertThat(code(decide(tenantOp, request, "approve"))).isEqualTo("FORBIDDEN");
    assertThat(decide(admin, request, "approve").statusCode()).isEqualTo(200);
    assertThat(Json.read(fresh.browser().get("/api/v1/admin/me").body()).path("status").asString())
        .isEqualTo("active");
    assertThat(fresh.browser().get("/api/v1/admin/requests").statusCode()).isEqualTo(200);
    // A disabled operator's session ends at once and it cannot sign in again.
    Fixtures.exec("UPDATE psc.platform_operator SET status = 'disabled' WHERE id = ?", fresh.id());
    assertThat(fresh.browser().get("/api/v1/admin/me").statusCode()).isEqualTo(401);
    Browser again = Browser.admin(adminPort());
    assertThat(
            Operators.login(
                    again,
                    fresh.subject(),
                    Operators.claims(fresh.email(), List.of(Operators.PACK_OPERATORS)))
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void identityProviderGroupsAloneNeverRaiseAnOperatorsRoles() {
    Operator admin = Operators.signIn(adminPort(), Operators.PLATFORM_ADMINS);
    Operator m = Operators.signInPending(adminPort(), "m-" + suffix, Operators.PACK_OPERATORS);
    String reason = "{\"reason\":\"Pack operations\"}";
    String first = activationRequest(m, reason);
    // A second, stale request from the same pending period.
    String stale = activationRequest(m, "{\"reason\":\"Pack operations again\"}");
    assertThat(decide(admin, first, "approve").statusCode()).isEqualTo(200);
    JsonNode failed = Json.read(decide(admin, stale, "approve").body());
    assertThat(failed.path("status").asString()).isEqualTo("failed");
    assertThat(failed.path("result").path("code").asString()).isEqualTo("ACTIVATION_STALE");
    // The IdP adds platform_admin: not effective until another platform_admin approves it.
    Browser browser = m.browser();
    assertThat(
            Operators.login(
                    browser,
                    m.subject(),
                    Operators.claims(
                        m.email(), List.of(Operators.PACK_OPERATORS, Operators.PLATFORM_ADMINS)))
                .statusCode())
        .isEqualTo(302);
    assertThat(Json.read(browser.get("/api/v1/admin/me").body()).path("roles").toString())
        .isEqualTo("[\"pack_operator\"]");
    assertThat(
            code(
                browser.post(
                    "/api/v1/admin/operators/" + admin.id() + "/credential-resets",
                    "{\"reason\":\"Trying to escalate\"}",
                    Map.of())))
        .isEqualTo("FORBIDDEN");
    String raise = activationRequest(m, "{\"reason\":\"Now also platform admin\"}");
    assertThat(decide(admin, raise, "approve").statusCode()).isEqualTo(200);
    assertThat(Json.read(browser.get("/api/v1/admin/me").body()).path("roles").toString())
        .isEqualTo("[\"pack_operator\",\"platform_admin\"]");
  }

  @Test
  void anOperatorWithSeveralKeysCanBeActivated() {
    Operator admin = Operators.signIn(adminPort(), Operators.PLATFORM_ADMINS);
    Operator m = Operators.signInPending(adminPort(), "keys-" + suffix, Operators.PACK_OPERATORS);
    // Extra keys whose ids sort differently in PostgreSQL (unsigned) and Java (signed).
    for (String id :
        List.of(
            "00000000-0000-4000-8000-" + "0".repeat(12),
            "ffffffff-0000-4000-8000-" + "0".repeat(12))) {
      Fixtures.exec(
          "INSERT INTO psc.operator_webauthn_credential (id, operator_id, credential_id,"
              + " attested_credential_data, uv_initialized) VALUES (?::uuid, ?, ?, ?, true)",
          id,
          m.id(),
          (id + "-credential").getBytes(java.nio.charset.StandardCharsets.US_ASCII),
          new byte[] {1});
    }
    String request = activationRequest(m, "{\"reason\":\"Primary and backup keys\"}");
    JsonNode decided = Json.read(decide(admin, request, "approve").body());
    assertThat(decided.path("status").asString()).as(decided.toString()).isEqualTo("approved");
    assertThat(Fixtures.text("SELECT status FROM psc.platform_operator WHERE id = ?", m.id()))
        .isEqualTo("active");
  }

  private String activationRequest(Operator op, String body) {
    return requestId(
        stepUpPost(
            op,
            "/api/v1/admin/me/activation-requests",
            "adminRequestActivation",
            "platform_operator",
            op.id().toString(),
            body));
  }

  @Test
  void theFirstPlatformAdminIsBootstrappedOnceOnly() {
    // Bootstrap needs no active operator: other tests' operators are set aside meanwhile.
    List<UUID> active =
        Fixtures.uuids("SELECT id FROM psc.platform_operator WHERE status = 'active'");
    Fixtures.exec("UPDATE psc.platform_operator SET status = 'disabled' WHERE status = 'active'");
    try {
      // Without the platform_admin group the configured subject is not bootstrapped.
      Operator noRole =
          Operators.signInPending(adminPort(), BOOTSTRAP_SUBJECT, Operators.PACK_OPERATORS);
      assertThat(
              Fixtures.text("SELECT status FROM psc.platform_operator WHERE id = ?", noRole.id()))
          .isEqualTo("pending");
      Fixtures.exec(
          "UPDATE psc.operator_webauthn_credential SET status = 'revoked' WHERE operator_id = ?",
          noRole.id());
      Operator first =
          Operators.signInPending(adminPort(), BOOTSTRAP_SUBJECT, Operators.PLATFORM_ADMINS);
      assertThat(Fixtures.text("SELECT status FROM psc.platform_operator WHERE id = ?", first.id()))
          .isEqualTo("active");
      assertThat(Fixtures.count("SELECT count(*) FROM psc.operator_bootstrap")).isEqualTo(1);
      // Never again: after losing its keys the same identity is pending like anyone else.
      Fixtures.exec(
          "UPDATE psc.operator_webauthn_credential SET status = 'revoked' WHERE operator_id = ?",
          first.id());
      Fixtures.exec("UPDATE psc.platform_operator SET status = 'pending' WHERE id = ?", first.id());
      Operator second =
          Operators.signInPending(adminPort(), BOOTSTRAP_SUBJECT, Operators.PLATFORM_ADMINS);
      assertThat(
              Fixtures.text("SELECT status FROM psc.platform_operator WHERE id = ?", second.id()))
          .isEqualTo("pending");
    } finally {
      for (UUID id : active) {
        Fixtures.exec("UPDATE psc.platform_operator SET status = 'active' WHERE id = ?", id);
      }
    }
  }

  @Test
  void adminWritesNeedStepUpAndTheRightRole() {
    Operator a = Operators.signIn(adminPort(), Operators.TENANT_OPERATORS);
    HttpResponse<String> noStepUp =
        a.browser().post("/api/v1/admin/source-register/sync", "{}", Map.of());
    assertThat(noStepUp.statusCode()).isEqualTo(403);
    assertThat(code(noStepUp)).isEqualTo("FORBIDDEN");
    Operator p = Operators.signIn(adminPort(), Operators.PACK_OPERATORS);
    HttpResponse<String> missing =
        p.browser().post("/api/v1/admin/source-register/sync", "{}", Map.of());
    assertThat(code(missing)).isEqualTo("STEP_UP_REQUIRED");
    // An assertion made on the customer portal's origin is refused on the admin side (L6).
    p.key().setOrigin(Passkey.ORIGIN);
    HttpResponse<String> wrongOrigin =
        stepUpPost(
            p,
            "/api/v1/admin/source-register/sync",
            "adminSyncSourceRegister",
            "source_register",
            "sync",
            "{}");
    assertThat(code(wrongOrigin)).isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void theAdminRoleReachesOnlyItsTables() throws Exception {
    try (Connection c =
            java.sql.DriverManager.getConnection(
                Containers.jdbcUrl(), "psc_admin", ADMIN_PASSWORD);
        Statement s = c.createStatement()) {
      for (String sql :
          List.of(
              "SELECT * FROM psc.organization",
              "SELECT * FROM psc.membership",
              "SELECT * FROM psc.audit_event",
              "SELECT * FROM psc.requirement_status")) {
        assertThatThrownBy(() -> s.executeQuery(sql)).as(sql).isInstanceOf(SQLException.class);
      }
    }
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      for (String sql :
          List.of(
              "SELECT * FROM psc.platform_operator",
              "SELECT * FROM psc.operator_webauthn_credential",
              "SELECT * FROM psc.operator_step_up_challenge",
              "SELECT * FROM psc.admin_idempotency",
              "SELECT * FROM psc.admin_spring_session",
              "SELECT * FROM psc.admin_spring_session_attributes",
              "SELECT * FROM psc.admin_request")) {
        assertThatThrownBy(() -> s.executeQuery(sql)).as(sql).isInstanceOf(SQLException.class);
      }
    }
  }
}
