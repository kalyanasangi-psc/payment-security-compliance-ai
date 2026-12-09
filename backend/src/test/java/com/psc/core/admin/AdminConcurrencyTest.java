package com.psc.core.admin;

import static com.psc.core.support.Operators.decide;
import static com.psc.core.support.Operators.stepUpPost;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.support.Browser;
import com.psc.core.support.Containers;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Operators;
import com.psc.core.support.Operators.Operator;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Races on the admin side (re-review coverage gaps): one idempotency key, concurrent first-key
 * enrolments, and two approvers deciding the same request at once.
 */
class AdminConcurrencyTest extends IntegrationTest {

  @Autowired private AdminListener admin;

  private static <T> List<T> concurrently(int n, Callable<T> task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<T>> futures = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        futures.add(
            pool.submit(() -> {
              start.await();
              return task.call();
            }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> f : futures) {
        results.add(f.get(120, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void oneIdempotencyKeyRunsTheActionOnce() throws Exception {
    Operator op = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    op.browser().csrfToken();
    UUID key = UUID.randomUUID();
    String body =
        "{\"action\":\"adminSyncSourceRegister\",\"resourceType\":\"source_register\","
            + "\"resourceId\":\"sync\",\"resourceDigest\":\""
            + "a".repeat(64)
            + "\"}";
    long before =
        Fixtures.count(
            "SELECT count(*) FROM psc.operator_step_up_challenge WHERE operator_id = ?", op.id());
    List<HttpResponse<String>> results =
        concurrently(
            6, () -> op.browser().post("/api/v1/admin/me/step-up-challenges", body, key, true));
    List<String> created = new ArrayList<>();
    for (HttpResponse<String> r : results) {
      assertThat(r.statusCode()).as(r.body()).isIn(201, 409);
      if (r.statusCode() == 201) {
        created.add(Json.read(r.body()).path("challengeId").asString());
      }
    }
    // At least one ran; every 201 is the same stored response; exactly one challenge exists.
    assertThat(created).isNotEmpty();
    assertThat(created.stream().distinct()).hasSize(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.operator_step_up_challenge WHERE operator_id = ?",
                op.id()))
        .isEqualTo(before + 1);
  }

  @Test
  void concurrentFirstKeyEnrolmentsRegisterOneKeyWithoutStepUp() throws Exception {
    String subject = "race-" + UUID.randomUUID();
    Browser browser = Browser.admin(admin.port());
    assertThat(
            Operators.login(
                    browser,
                    subject,
                    Operators.claims(
                        subject + "@ops.example.test", List.of(Operators.PACK_OPERATORS)))
                .statusCode())
        .isEqualTo(302);
    browser.csrfToken();
    List<HttpResponse<String>> results =
        concurrently(2, () -> Passkey.operator().register(browser));
    long registered = results.stream().filter(r -> r.statusCode() == 201).count();
    assertThat(registered)
        .as(results.stream().map(HttpResponse::body).toList().toString())
        .isEqualTo(1);
    for (HttpResponse<String> r : results) {
      if (r.statusCode() != 201) {
        // Refused because a key now exists: the second enrolment needs step-up.
        assertThat(r.statusCode()).as(r.body()).isIn(403, 409);
      }
    }
    UUID operatorId =
        UUID.fromString(
            Json.read(browser.get("/api/v1/admin/me").body()).path("operatorId").asString());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.operator_webauthn_credential"
                    + " WHERE operator_id = ? AND status = 'active'",
                operatorId))
        .isEqualTo(1);
  }

  @Test
  void twoApproversRacingDecideARequestOnce() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    Operator requester = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    Operator a = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    Operator b = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    String body =
        Passkey.json()
            .writeValueAsString(
                Map.of(
                    "name",
                    "Race " + suffix,
                    "geography",
                    "eu",
                    "idp",
                    Map.of("issuer", Containers.issuer(), "idpKey", "race-" + suffix),
                    "verifiedDomains",
                    List.of("race-" + suffix + ".test"),
                    "domainEvidence",
                    "DNS TXT record checked by the operator",
                    "firstAdminEmail",
                    "admin@race-" + suffix + ".test"));
    HttpResponse<String> requested =
        stepUpPost(
            requester,
            "/api/v1/admin/tenants",
            "adminProvisionTenant",
            "admin_request",
            "new",
            body);
    assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
    String request = Json.read(requested.body()).path("reviewId").asString();
    List<Operator> approvers = List.of(a, b);
    int[] next = {0};
    List<HttpResponse<String>> results =
        concurrently(
            2,
            () -> {
              Operator op;
              synchronized (next) {
                op = approvers.get(next[0]++);
              }
              return decide(op, request, "approve");
            });
    assertThat(results.stream().filter(r -> r.statusCode() == 200).count()).isEqualTo(1);
    assertThat(results.stream().filter(r -> r.statusCode() == 409).count())
        .as(results.stream().map(HttpResponse::body).toList().toString())
        .isEqualTo(1);
    assertThat(Fixtures.count("SELECT count(*) FROM psc.tenant WHERE name = ?", "Race " + suffix))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action ="
                    + " 'adminDecideRequest' AND details ->> 'requestId' = ?"
                    + " AND occurred_at > ?",
                request,
                java.sql.Timestamp.from(Instant.now().minusSeconds(600))))
        .isEqualTo(1);
  }
}
