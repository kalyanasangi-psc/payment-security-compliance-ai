package com.psc.core.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.core.shared.persistence.AdminIdempotency;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Faults;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Operators;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Release gate 21, workflow failure recovery (NFR-AVL-06/07): "0 lost decisions and 0 duplicate
 * side effects in the fault-injection suite". Each case applies a human decision or a pipeline or
 * admin side effect, injects a fault (a lost answer, a database connection killed mid-transaction,
 * concurrent retries with one key, a crash before commit), lets the client retry with the same
 * Idempotency-Key, and counts the effects in the database: the domain row, success audit rows and
 * outbox events. A case passes with exactly one effect: none is lost, none is duplicated.
 *
 * <p>The AI worker kill is in {@code agentrun.WorkflowRecoveryAiGateTest}. Synthetic data only. The
 * report is {@code build/workflow-recovery-report.json}; limitations are listed in it, not hidden.
 */
class WorkflowRecoveryGateTest extends IntegrationTest {

  static final Path REPORT = Path.of("build/workflow-recovery-report.json");
  static final Duration LOCK_WAIT = Duration.ofSeconds(3); // inside the 5 s lock timeout

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private AdminListener admin;
  @Autowired private AdminIdempotency adminIdempotency;
  @Autowired private AdminDatabase adminDb;

  @TempDir Path artifacts;

  /** One case's outcome; {@code lost} and {@code duplicates} count effects. */
  record Result(
      String id,
      String group,
      String fault,
      int lost,
      int duplicates,
      List<Integer> statuses,
      String note,
      boolean passed) {}

  /** Effects recorded for one subject: success audit rows and outbox events. */
  record Effects(long audit, long outbox) {
    static Effects of(String subject) {
      return new Effects(
          Fixtures.count(
              "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'success'",
              subject),
          Fixtures.count("SELECT count(*) FROM psc.outbox_event WHERE subject_id = ?", subject));
    }

    Effects minus(Effects before) {
      return new Effects(audit - before.audit, outbox - before.outbox);
    }
  }

  @Test
  void gate21WorkflowFailureRecovery() throws Exception {
    List<Result> results = new ArrayList<>();
    List<Case> cases =
        List.of(
            new Case(
                "H1",
                "human_decision",
                "review decision: answer lost, same-key retry",
                this::reviewDecisionLostAnswer),
            new Case(
                "H2",
                "human_decision",
                "review decision: 4 concurrent same-key requests",
                this::reviewDecisionConcurrent),
            new Case(
                "H3",
                "human_decision",
                "review decision: database connection killed mid-transaction, then retry",
                this::reviewDecisionConnectionKilled),
            new Case(
                "H4",
                "human_decision",
                "lifecycle transition: answer lost, same-key retry",
                this::transitionLostAnswer),
            new Case(
                "H5",
                "human_decision",
                "scope decision: answer lost, then 4 concurrent same-key retries",
                this::scopeDecisionRetries),
            new Case(
                "E1",
                "evidence_intake",
                "acceptance report: answer lost, the same report again",
                this::evidenceAcceptRetried),
            new Case(
                "E2",
                "evidence_intake",
                "acceptance report: 2 concurrent deliveries",
                this::evidenceAcceptConcurrent),
            new Case(
                "D1",
                "admin",
                "admin action: crash after the action, before commit; retry",
                this::adminCrashBeforeCommit),
            new Case(
                "D2",
                "admin",
                "admin pack action refused: the denial commits, the key is freed, the step-up is"
                    + " spent",
                this::adminRefusalCommits),
            new Case(
                "D3",
                "admin",
                "admin decision refused inside its transaction (rolled back): the step-up stays"
                    + " spent",
                this::adminRolledBackRefusalSpendsStepUp));
    try {
      for (Case c : cases) {
        Result r = null;
        try {
          r = c.run().get();
        } finally {
          // A case that threw is reported as an error, then the exception fails the test.
          results.add(
              r != null
                  ? r
                  : new Result(
                      c.id(), c.group(), c.fault(), -1, -1, List.of(), "error: threw", false));
        }
      }
    } finally {
      write(results);
    }
    assertThat(results)
        .as("gate 21 results (see %s)", REPORT)
        .allSatisfy(r -> {
          assertThat(r.passed()).as(r.id() + " " + r.fault() + ": " + r.note()).isTrue();
          assertThat(r.lost()).as(r.id() + " lost").isZero();
          assertThat(r.duplicates()).as(r.id() + " duplicates").isZero();
        });
  }

  // ---------- Human decisions ----------

  /** An open profile-confirmation review on a fresh assessment, decided by the owner. */
  private String openReview(AssessmentWorld world) {
    String assessment = world.createAssessment(world.manager);
    AssessmentWorld.move(world.manager, assessment, "discovery", "profile_confirmation");
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
            + " AND kind = 'profile_confirmation' AND status = 'open'",
        assessment);
  }

  /** The decision request the owner's client would send, with its step-up assertion. */
  private record Request(
      Actor by, String path, String body, UUID key, Map<String, String> headers) {
    HttpResponse<String> send() {
      return by.browser().post(path, body, key, headers);
    }
  }

  private static Request decision(Actor by, String reviewId) {
    JsonNodeEtag task = JsonNodeEtag.of(by, reviewId);
    String body = "{\"decision\":\"approve\",\"rationale\":\"Reviewed\"}";
    String assertion =
        by.key()
            .approve(
                by.browser(),
                "decideReview",
                "review_task",
                reviewId,
                AssessmentWorld.bound(task.etag(), body));
    return new Request(
        by,
        "/api/v1/reviews/" + reviewId + "/decision",
        body,
        UUID.randomUUID(),
        Map.of("If-Match", task.etag(), "X-Step-Up-Assertion", assertion));
  }

  private record JsonNodeEtag(String etag) {
    static JsonNodeEtag of(Actor by, String reviewId) {
      var task = AssessmentWorld.task(by, reviewId);
      assertThat(task).as("review %s in the decider's queue", reviewId).isNotNull();
      return new JsonNodeEtag(task.path("etag").asString());
    }
  }

  /** Moves a new assessment to scoping (profile confirmed by the product owner). */
  static void toScoping(AssessmentWorld world, String assessment) {
    AssessmentWorld.move(world.manager, assessment, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            assessment);
    assertThat(AssessmentWorld.decide(world.owner, profile, "approve").statusCode()).isEqualTo(200);
    AssessmentWorld.move(world.manager, assessment, "scoping");
  }

  private static long decided(String reviewId) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.review_task WHERE id = ?::uuid AND status <> 'open'", reviewId);
  }

  /** Lost and duplicate counts for a case with one expected effect. */
  private static Result judge(
      String id,
      String group,
      String fault,
      boolean applied,
      Effects delta,
      List<Integer> statuses,
      String note) {
    int lost = applied && delta.audit() >= 1 ? 0 : 1;
    int duplicates = (int) Math.max(0, delta.audit() - 1) + (int) Math.max(0, delta.outbox() - 1);
    return new Result(
        id, group, fault, lost, duplicates, statuses, note, lost == 0 && duplicates == 0);
  }

  private Result reviewDecisionLostAnswer() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("h1"), "sds-1");
    String review = openReview(world);
    Request request = decision(world.owner, review);
    Effects before = Effects.of(review);
    HttpResponse<String> first = request.send(); // the answer is "lost": the client retries
    HttpResponse<String> retry = request.send();
    Effects delta = Effects.of(review).minus(before);
    boolean sameAnswer = sameAnswer(first, retry);
    Result r =
        judge(
            "H1",
            "human_decision",
            "review decision: answer lost, same-key retry",
            first.statusCode() == 200 && decided(review) == 1,
            delta,
            List.of(first.statusCode(), retry.statusCode()),
            sameAnswer
                ? "retry replayed the stored answer"
                : "retry answer differs: " + retry.body());
    return sameAnswer ? r : fail(r);
  }

  private Result reviewDecisionConcurrent() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("h2"), "sds-1");
    String review = openReview(world);
    Request request = decision(world.owner, review);
    Effects before = Effects.of(review);
    List<HttpResponse<String>> answers = concurrently(4, request::send);
    // Anything still in progress is retried once, as a client would.
    HttpResponse<String> settle = request.send();
    Effects delta = Effects.of(review).minus(before);
    List<Integer> statuses =
        new ArrayList<>(answers.stream().map(HttpResponse::statusCode).toList());
    statuses.add(settle.statusCode());
    // 412: a concurrent duplicate that passed the replay lookup before the winner committed is
    // refused by the If-Match check (stale task version) instead of getting the stored answer;
    // nothing is applied twice (known debt).
    boolean allowed = statuses.stream().allMatch(s -> s == 200 || s == 409 || s == 412);
    Result r =
        judge(
            "H2",
            "human_decision",
            "review decision: 4 concurrent same-key requests",
            settle.statusCode() == 200 && decided(review) == 1,
            delta,
            statuses,
            allowed
                ? "200, 409 in progress or 412 stale If-Match; the retry got the stored answer"
                : "unexpected status");
    return allowed ? r : fail(r);
  }

  private Result reviewDecisionConnectionKilled() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("h3"), "sds-1");
    String review = openReview(world);
    Request request = decision(world.owner, review);
    Effects before = Effects.of(review);
    HttpResponse<String> killed;
    Faults.Held held =
        Faults.lock(
            "SELECT 1 FROM psc.review_task WHERE id = ?::uuid FOR UPDATE", UUID.fromString(review));
    try {
      CompletableFuture<HttpResponse<String>> pending =
          CompletableFuture.supplyAsync(request::send);
      Faults.terminate(Faults.awaitLockWaiter("psc_app", LOCK_WAIT));
      killed = pending.get(60, TimeUnit.SECONDS);
    } finally {
      held.close();
    }
    long afterKill = decided(review);
    HttpResponse<String> retry = request.send();
    Effects delta = Effects.of(review).minus(before);
    Result r =
        judge(
            "H3",
            "human_decision",
            "review decision: database connection killed mid-transaction, then retry",
            retry.statusCode() == 200 && decided(review) == 1,
            delta,
            List.of(killed.statusCode(), retry.statusCode()),
            afterKill == 0
                ? "the killed transaction rolled back; the retry applied it once"
                : "the killed request was applied before the retry");
    return killed.statusCode() >= 500 && afterKill == 0 ? r : fail(r);
  }

  private Result transitionLostAnswer() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("h4"), "sds-1");
    String assessment = world.createAssessment(world.manager);
    Request request =
        new Request(
            world.manager,
            "/api/v1/assessments/" + assessment + "/lifecycle-transitions",
            "{\"to\":\"discovery\"}",
            UUID.randomUUID(),
            Map.of("If-Match", AssessmentWorld.etag(world.manager, assessment)));
    String version = currentVersion(assessment);
    long historyBefore = transitions(version);
    Effects before = Effects.of(version);
    HttpResponse<String> first = request.send();
    HttpResponse<String> retry = request.send();
    Effects delta = Effects.of(version).minus(before);
    long applied = transitions(version) - historyBefore;
    boolean sameAnswer = sameAnswer(first, retry);
    int duplicates = (int) Math.max(0, applied - 1) + (int) Math.max(0, delta.outbox() - 1);
    int lost = first.statusCode() == 200 && applied >= 1 ? 0 : 1;
    return new Result(
        "H4",
        "human_decision",
        "lifecycle transition: answer lost, same-key retry",
        lost,
        duplicates,
        List.of(first.statusCode(), retry.statusCode()),
        sameAnswer
            ? "retry replayed the stored answer"
            : "no duplicate, but the retry did not get the stored answer (known debt: If-Match is"
                + " checked before the replay): "
                + retry.statusCode(),
        lost == 0 && duplicates == 0);
  }

  private static String currentVersion(String assessment) {
    return Fixtures.text(
        "SELECT v.id::text FROM psc.assessment_version v JOIN psc.assessment a"
            + " ON a.id = v.assessment_id AND v.version_no = a.current_version_no"
            + " WHERE a.id = ?::uuid",
        assessment);
  }

  private static long transitions(String version) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'success'"
            + " AND action = 'transitionAssessmentLifecycle'",
        version);
  }

  private Result scopeDecisionRetries() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("h5"), "sds-1");
    String assessment = world.createAssessment(world.manager);
    toScoping(world, assessment);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("componentRef", "payments-db");
    body.put("category", "cde");
    body.put("decision", "in");
    body.put("justification", "Stores the synthetic data set");
    Request request =
        new Request(
            world.manager,
            "/api/v1/assessments/" + assessment + "/scope-decisions",
            Passkey.json().writeValueAsString(body),
            UUID.randomUUID(),
            Map.of());
    HttpResponse<String> first = request.send();
    List<HttpResponse<String>> retries = concurrently(4, request::send);
    long rows =
        Fixtures.count(
            "SELECT count(*) FROM psc.scope_decision WHERE version_id = ?::uuid"
                + " AND component_ref = 'payments-db'",
            currentVersion(assessment));
    List<Integer> statuses = new ArrayList<>(List.of(first.statusCode()));
    retries.forEach(r -> statuses.add(r.statusCode()));
    boolean replayed = retries.stream().allMatch(r -> sameAnswer(r, first));
    int lost = first.statusCode() == 201 && rows >= 1 ? 0 : 1;
    int duplicates = (int) Math.max(0, rows - 1);
    return new Result(
        "H5",
        "human_decision",
        "scope decision: answer lost, then 4 concurrent same-key retries",
        lost,
        duplicates,
        statuses,
        replayed ? "every retry replayed the stored answer" : "a retry answer differed",
        lost == 0 && duplicates == 0 && replayed);
  }

  // ---------- Evidence intake ----------

  private String collecting(AssessmentWorld world) {
    String assessment = world.createAssessment(world.manager);
    toScoping(world, assessment);
    return assessment;
  }

  private static long versions(UUID upload) {
    return Fixtures.count("SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", upload);
  }

  private Result evidenceAcceptRetried() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("e1"), "sds-1");
    String assessment = collecting(world);
    UUID upload = AgentEvidence.parsedUpload(intake, world.owner, assessment, "SDS-1.1");
    EvidenceIntake.Result first = AgentEvidence.acceptReport(intake, world.tenant.id(), upload);
    // The pipeline did not get the answer and sends the same report again.
    EvidenceIntake.Result again = AgentEvidence.acceptReport(intake, world.tenant.id(), upload);
    Effects effects = Effects.of(first.evidenceId().toString());
    long v = versions(upload);
    int lost = "accepted".equals(first.stage()) && v >= 1 ? 0 : 1;
    int duplicates = (int) Math.max(0, v - 1) + (int) Math.max(0, effects.outbox() - 1);
    boolean same = !again.changed() && first.evidenceId().equals(again.evidenceId());
    return new Result(
        "E1",
        "evidence_intake",
        "acceptance report: answer lost, the same report again",
        lost,
        duplicates,
        List.of(),
        same ? "the repeat changed nothing and named the same evidence" : "the repeat differed",
        lost == 0 && duplicates == 0 && same);
  }

  private Result evidenceAcceptConcurrent() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts.resolve("e2"), "sds-1");
    String assessment = collecting(world);
    UUID upload = AgentEvidence.parsedUpload(intake, world.owner, assessment, "SDS-1.1");
    List<Object> outcomes =
        concurrently(
            2,
            () -> {
              try {
                return AgentEvidence.acceptReport(intake, world.tenant.id(), upload);
              } catch (EvidenceIntake.Refused
                  | org.springframework.dao.DataAccessException
                  | com.psc.core.shared.web.ApiException e) {
                return e.getClass().getSimpleName();
              }
            });
    long v = versions(upload);
    UUID evidence =
        UUID.fromString(
            Fixtures.text(
                "SELECT evidence_id::text FROM psc.evidence_version WHERE upload_id = ?", upload));
    long outbox = Effects.of(evidence.toString()).outbox();
    int lost = v >= 1 ? 0 : 1;
    int duplicates = (int) Math.max(0, v - 1) + (int) Math.max(0, outbox - 1);
    return new Result(
        "E2",
        "evidence_intake",
        "acceptance report: 2 concurrent deliveries",
        lost,
        duplicates,
        List.of(),
        "outcomes: " + outcomes,
        lost == 0 && duplicates == 0);
  }

  // ---------- Admin ----------

  /**
   * Fix (b): the action writes through the admin database, then the process "crashes" before the
   * commit (a before-commit hook throws once). Nothing may stay committed and the key must be free;
   * the retry with the same key runs the action once and stores its answer; a later replay returns
   * it without running the action again.
   */
  private Result adminCrashBeforeCommit() {
    UUID operator = Operators.signIn(admin.port(), Operators.PACK_OPERATORS).id();
    UUID key = UUID.randomUUID();
    String route = "gate21Probe:" + key;
    AtomicBoolean crashed = new AtomicBoolean();
    List<Integer> statuses = new ArrayList<>();
    java.util.function.Supplier<Object> action =
        () -> {
          adminDb.inTransaction(jdbc ->
              jdbc.sql(
                      "INSERT INTO admin_idempotency (operator_id, route, idem_key, request_hash,"
                          + " response_status, response_body, reservation) VALUES (:o, :r,"
                          + " gen_random_uuid(), :h, 200, '{}'::jsonb, gen_random_uuid())")
                  .param("o", operator)
                  .param("r", "gate21Effect:" + key)
                  .param("h", "0".repeat(64))
                  .update());
          if (crashed.compareAndSet(false, true)) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                      throw new IllegalStateException("simulated crash before commit");
                    }
                  });
            } else {
              // Before fix (b) the action had already committed here.
              throw new IllegalStateException("simulated crash after the action");
            }
          }
          return Map.of("applied", true);
        };
    Map<String, Object> request = Map.of("probe", key.toString());
    try {
      adminIdempotency.execute(operator, route, key, request, HttpStatus.CREATED, action);
      statuses.add(201);
    } catch (IllegalStateException e) {
      statuses.add(500);
    }
    long afterCrash = effects(key);
    long reserved = reservations(operator, route, key);
    statuses.add(
        adminIdempotency
            .execute(operator, route, key, request, HttpStatus.CREATED, action)
            .getStatusCode()
            .value());
    statuses.add(
        adminIdempotency
            .execute(operator, route, key, request, HttpStatus.CREATED, action)
            .getStatusCode()
            .value());
    long total = effects(key);
    int lost = total >= 1 ? 0 : 1;
    int duplicates = (int) Math.max(0, total - 1);
    boolean clean = afterCrash == 0 && reserved == 0;
    return new Result(
        "D1",
        "admin",
        "admin action: crash after the action, before commit; retry",
        lost,
        duplicates,
        statuses,
        clean
            ? "the crash left nothing committed and the key free"
            : "after the crash: effects=" + afterCrash + " reservations=" + reserved,
        lost == 0 && duplicates == 0 && clean);
  }

  private static String code(HttpResponse<String> response) {
    return com.psc.core.support.Json.read(response.body()).path("code").asString();
  }

  /** D2: a 4xx refusal inside the joined action commits what it recorded and frees the key. */
  private Result adminRefusalCommits() {
    Operators.Operator op = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    String pack = "gate21-missing-" + UUID.randomUUID().toString().substring(0, 8);
    String body = "{\"tenantId\":\"" + UUID.randomUUID() + "\"}";
    String assertion = op.key().approve(op.browser(), "adminEntitlePack", "pack", pack, body);
    long denied = packDenials(op.id());
    UUID key = UUID.randomUUID();
    String path = "/api/v1/admin/packs/" + pack + "/entitlements";
    HttpResponse<String> first =
        op.browser().post(path, body, key, Map.of("X-Step-Up-Assertion", assertion));
    long keyRows =
        Fixtures.count(
            "SELECT count(*) FROM psc.admin_idempotency WHERE operator_id = ? AND idem_key = ?",
            op.id(),
            key);
    long deniedRows = packDenials(op.id()) - denied;
    HttpResponse<String> reused =
        op.browser().post(path, body, UUID.randomUUID(), Map.of("X-Step-Up-Assertion", assertion));
    boolean refused =
        first.statusCode() >= 400 && first.statusCode() < 500 && !code(first).startsWith("STEP_UP");
    boolean spent = reused.statusCode() == 403 && "STEP_UP_INVALID".equals(code(reused));
    boolean ok = refused && keyRows == 0 && deniedRows == 1 && spent;
    return new Result(
        "D2",
        "admin",
        "admin pack action refused: the denial commits, the key is freed, the step-up is spent",
        deniedRows >= 1 ? 0 : 1,
        (int) Math.max(0, deniedRows - 1),
        List.of(first.statusCode(), reused.statusCode()),
        "first "
            + code(first)
            + ", denied rows "
            + deniedRows
            + ", key rows "
            + keyRows
            + ", reused assertion "
            + code(reused),
        ok);
  }

  private static long packDenials(UUID operator) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'adminPackAction'"
            + " AND outcome = 'denied' AND details ->> 'operator' = ?",
        operator.toString());
  }

  /**
   * D3: a refusal thrown inside a nested admin transaction marks the idempotency transaction
   * rollback-only; the step-up spent before it must stay spent (review M2).
   */
  private Result adminRolledBackRefusalSpendsStepUp() {
    Operators.Operator requester = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    Operators.Operator packOperator = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    Map<String, Object> provision = new LinkedHashMap<>();
    provision.put("name", "Gate 21 " + suffix);
    provision.put("geography", "eu");
    provision.put(
        "idp",
        Map.of("issuer", com.psc.core.support.Containers.issuer(), "idpKey", "idp-g21-" + suffix));
    provision.put("verifiedDomains", List.of("g21-" + suffix + ".test"));
    provision.put("domainEvidence", "DNS TXT record checked by the operator");
    provision.put("firstAdminEmail", "first@g21-" + suffix + ".test");
    String provisionBody = Passkey.json().writeValueAsString(provision);
    HttpResponse<String> requested =
        Operators.stepUpPost(
            requester,
            "/api/v1/admin/tenants",
            "adminProvisionTenant",
            "admin_request",
            "new",
            provisionBody);
    assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
    String request = com.psc.core.support.Json.read(requested.body()).path("reviewId").asString();
    String body = "{\"decision\":\"approve\",\"rationale\":\"Checked\"}";
    String assertion =
        packOperator
            .key()
            .approve(packOperator.browser(), "adminDecideRequest", "admin_request", request, body);
    String path = "/api/v1/admin/requests/" + request + "/decision";
    HttpResponse<String> first =
        packOperator
            .browser()
            .post(path, body, UUID.randomUUID(), Map.of("X-Step-Up-Assertion", assertion));
    HttpResponse<String> reused =
        packOperator
            .browser()
            .post(path, body, UUID.randomUUID(), Map.of("X-Step-Up-Assertion", assertion));
    long decided =
        Fixtures.count(
            "SELECT count(*) FROM psc.admin_request WHERE id = ?::uuid AND status <> 'pending'",
            request);
    boolean ok =
        first.statusCode() == 403
            && "FORBIDDEN".equals(code(first))
            && reused.statusCode() == 403
            && "STEP_UP_INVALID".equals(code(reused))
            && decided == 0;
    return new Result(
        "D3",
        "admin",
        "admin decision refused inside its transaction (rolled back): the step-up stays spent",
        0,
        (int) decided,
        List.of(first.statusCode(), reused.statusCode()),
        "first " + code(first) + ", reused assertion " + code(reused) + ", decided " + decided,
        ok);
  }

  private static long effects(UUID key) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.admin_idempotency WHERE route = ?", "gate21Effect:" + key);
  }

  private static long reservations(UUID operator, String route, UUID key) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.admin_idempotency WHERE operator_id = ? AND route = ?"
            + " AND idem_key = ?",
        operator,
        route,
        key);
  }

  // ---------- Support ----------

  @FunctionalInterface
  interface CaseBody {
    Result get() throws Exception;
  }

  record Case(String id, String group, String fault, CaseBody run) {}

  /** Same status and the same JSON (stored answers come back from jsonb, keys reordered). */
  static boolean sameAnswer(HttpResponse<String> a, HttpResponse<String> b) {
    return a.statusCode() == b.statusCode()
        && com.psc.core.support.Json.read(a.body())
            .equals(com.psc.core.support.Json.read(b.body()));
  }

  private static Result fail(Result r) {
    return new Result(
        r.id(), r.group(), r.fault(), r.lost(), r.duplicates(), r.statuses(), r.note(), false);
  }

  static <T> List<T> concurrently(int n, Callable<T> task) throws Exception {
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
      List<T> out = new ArrayList<>();
      for (Future<T> f : futures) {
        out.add(f.get(120, TimeUnit.SECONDS));
      }
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  static void write(List<Result> results) throws Exception {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("gate", 21);
    report.put("suite", "workflow-recovery");
    report.put("generatedAt", Instant.now().toString());
    report.put("cases", results.size());
    report.put("executed", results.stream().filter(r -> r.lost() >= 0).count());
    report.put("lost", results.stream().mapToInt(r -> Math.max(0, r.lost())).sum());
    report.put("duplicates", results.stream().mapToInt(r -> Math.max(0, r.duplicates())).sum());
    report.put("results", results);
    report.put("limitations", LIMITATIONS);
    report.put("passed", results.stream().allMatch(Result::passed));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(
        REPORT, Passkey.json().writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }

  static final List<String> LIMITATIONS =
      List.of(
          "No outbox relay or consumer exists (ADR-0002 unbuilt): duplicate delivery of outbox"
              + " events is not covered; outbox rows are counted at the producer only",
          "No pod-level kill of Core and no real database failover (Multi-AZ); faults are a"
              + " terminated database connection, a crash before commit and lost answers",
          "No SQS redelivery (AWS increment); the pipeline's redelivery is covered by the"
              + " evidence-collection gate report",
          "Agent-run expiry and pending-cancel races and the audit batcher are covered by"
              + " AgentRunExpiryTest, AgentRunPendingCancelTest and AuditMerkleIntegrationTest,"
              + " not re-run here",
          "A worker killed mid-run does not resume (FR-AI-03 open gap): the run fails at its"
              + " segment deadline; see workflow-recovery-ai-report.json");
}
