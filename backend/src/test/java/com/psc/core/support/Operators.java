package com.psc.core.support;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Signs in synthetic platform operators through the workforce issuer (ADR-0034). */
public final class Operators {

  public static final String PLATFORM_ADMINS = "psc-platform-admins";
  public static final String PACK_OPERATORS = "psc-pack-operators";
  public static final String TENANT_OPERATORS = "psc-tenant-operators";

  private Operators() {}

  /** A signed-in operator with an enrolled passkey. */
  public record Operator(Browser browser, Passkey key, String subject, String email, UUID id) {}

  /** Workforce claims: verified email, groups and a fresh auth_time. */
  public static String claims(String email, List<String> groups) {
    return claims(email, true, groups);
  }

  /** Workforce claims with a chosen {@code email_verified}. */
  public static String claims(String email, boolean emailVerified, List<String> groups) {
    return Passkey.json()
        .writeValueAsString(
            Map.of(
                "email",
                email,
                "email_verified",
                emailVerified,
                "groups",
                groups,
                "auth_time",
                Instant.now().getEpochSecond()));
  }

  /** Signs in on the admin port (returns the callback response; 302 on success). */
  public static HttpResponse<String> login(Browser browser, String subject, String claimsJson) {
    return browser.login(subject, claimsJson);
  }

  /** Signs in an operator with the given groups and enrols a passkey. */
  public static Operator signIn(int adminPort, String... groups) {
    return signInAs(adminPort, "op-" + UUID.randomUUID(), groups);
  }

  /** Signs in an operator with a chosen IdP subject (for segregation-of-duties tests). */
  public static Operator signInAs(int adminPort, String subject, String... groups) {
    return signInWithEmail(
        adminPort,
        subject,
        subject.toLowerCase(java.util.Locale.ROOT) + "@ops.example.test",
        true,
        groups);
  }

  /** Signs in an active operator with a chosen e-mail, verified or not (pack SoD tests). */
  public static Operator signInWithEmail(
      int adminPort, String subject, String email, boolean emailVerified, String... groups) {
    Browser browser = Browser.admin(adminPort);
    HttpResponse<String> done =
        login(browser, subject, claims(email, emailVerified, List.of(groups)));
    if (done.statusCode() != 302) {
      throw new IllegalStateException(
          "operator sign-in failed: " + done.statusCode() + " " + done.body());
    }
    Passkey key = Passkey.operator().enrol(browser);
    JsonNode me = Json.read(browser.get("/api/v1/admin/me").body());
    UUID id = UUID.fromString(me.path("operatorId").asString());
    // Fixture: activated directly (the activation flow itself is tested in AdminOperationsTest).
    Fixtures.exec(
        "UPDATE psc.platform_operator SET status = 'active', approved_roles ="
            + " ARRAY['platform_admin', 'pack_operator', 'tenant_operator'] WHERE id = ?",
        id);
    return new Operator(browser, key, subject, email, id);
  }

  /** Signs in an operator and enrols a key, leaving it pending (not activated). */
  public static Operator signInPending(int adminPort, String subject, String... groups) {
    String email = subject.toLowerCase(java.util.Locale.ROOT) + "@ops.example.test";
    Browser browser = Browser.admin(adminPort);
    HttpResponse<String> done = login(browser, subject, claims(email, List.of(groups)));
    if (done.statusCode() != 302) {
      throw new IllegalStateException(
          "operator sign-in failed: " + done.statusCode() + " " + done.body());
    }
    Passkey key = Passkey.operator().enrol(browser);
    JsonNode me = Json.read(browser.get("/api/v1/admin/me").body());
    return new Operator(
        browser, key, subject, email, UUID.fromString(me.path("operatorId").asString()));
  }

  /** POSTs with the operator's step-up approval of exactly this request. */
  public static HttpResponse<String> stepUpPost(
      Operator op, String path, String action, String type, String id, String body) {
    return op.browser()
        .post(
            path,
            body,
            Map.of("X-Step-Up-Assertion", op.key().approve(op.browser(), action, type, id, body)));
  }

  /** Approves or rejects a request as {@code op}. */
  public static HttpResponse<String> decide(Operator op, String requestId, String decision) {
    String body = "{\"decision\":\"" + decision + "\",\"rationale\":\"Checked\"}";
    return stepUpPost(
        op,
        "/api/v1/admin/requests/" + requestId + "/decision",
        "adminDecideRequest",
        "admin_request",
        requestId,
        body);
  }
}
