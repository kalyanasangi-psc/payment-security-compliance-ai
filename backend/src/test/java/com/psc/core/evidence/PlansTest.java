package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.report;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.commercial.internal.StatementRuns;
import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Operators;
import com.psc.core.support.Operators.Operator;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Plans, their limits and end, and closed months (V40, ADR-0026 amendment). No payments. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class PlansTest extends IntegrationTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Autowired private AdminListener admin;
  @Autowired private StatementRuns statements;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private Operator one;
  private Operator two;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    one = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    two = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
  }

  // ---------- Steps ----------

  private static String code(HttpResponse<String> response) {
    JsonNode body = Json.read(response.body());
    JsonNode violations = body.path("violations");
    return violations.isEmpty()
        ? body.path("code").asString()
        : violations.get(0).path("code").asString();
  }

  private HttpResponse<String> ask(
      Operator by, String plan, int version, boolean trial, String end) {
    String tenant = world.tenant.id().toString();
    String body =
        "{\"planId\":\""
            + plan
            + "\",\"planVersion\":"
            + version
            + ",\"trial\":"
            + trial
            + (end == null ? "" : ",\"endsOn\":\"" + end + "\"")
            + "}";
    return Operators.stepUpPost(
        by,
        "/api/v1/admin/tenants/" + tenant + "/plan-assignments",
        "adminAssignPlan",
        "tenant",
        tenant,
        body);
  }

  private void assign(String plan, boolean trial, String end) {
    HttpResponse<String> asked = ask(one, plan, 1, trial, end);
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    JsonNode done =
        ok(Operators.decide(two, Json.read(asked.body()).path("reviewId").asString(), "approve"));
    assertThat(done.path("status").asString()).as(done.toString()).isEqualTo("approved");
  }

  private JsonNode plan(Actor by) {
    JsonNode plan = ok(by.browser().get("/api/v1/plan"));
    OpenApiSchemas.assertValid("Plan", plan);
    return plan;
  }

  private JsonNode closed(Actor by) {
    JsonNode page = ok(by.browser().get("/api/v1/statements"));
    OpenApiSchemas.assertValid("StatementPage", page);
    return page.path("items");
  }

  private long limit(String quota) {
    return ok(world.admin.browser().get("/api/v1/usage"))
        .path("limits")
        .valueStream()
        .filter(l -> l.path("quota").asString().equals(quota))
        .findFirst()
        .orElseThrow()
        .path("limit")
        .asLong();
  }

  private HttpResponse<String> create() {
    return world
        .manager
        .browser()
        .post(
            "/api/v1/assessments",
            "{\"environmentId\":\""
                + world.environmentId
                + "\",\"packIds\":[\""
                + world.packId
                + "\"],\"name\":\"One more\"}");
  }

  private void ended() throws Exception {
    replica(
        "UPDATE psc.subscription SET ends_on = '"
            + TODAY.minusDays(1)
            + "' WHERE tenant_id = '"
            + world.tenant.id()
            + "'");
  }

  private static void replica(String sql) throws Exception {
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(sql);
    }
  }

  // ---------- Limits ----------

  @Test
  void withoutAPlanNothingChanges() {
    JsonNode page = plan(world.manager);
    assertThat(page.path("plan").isNull()).isTrue();
    assertThat(page.path("thisMonth").isNull()).isTrue();
    assertThat(page.path("standards").get(0).path("packId").asString()).isEqualTo(world.packId);
    assertThat(limit("assessments")).isEqualTo(50);
    statements.close();
    assertThat(closed(world.admin)).isEmpty();
  }

  @Test
  void theLimitsOfThePlanCountAtOnceAndASmallerOneTakesNothingAway() throws Exception {
    String first = world.createAssessment(world.manager);
    for (int i = 0; i < 5; i++) {
      created(create());
    }
    assign("starter", false, null);
    assertThat(limit("assessments")).isEqualTo(5);
    assertThat(limit("ai_runs")).isEqualTo(1);
    assertThat(limit("ai_cost")).isEqualTo(10_000_000);
    assertThat(limit("storage")).isEqualTo(5L << 30);
    HttpResponse<String> seventh = create();
    assertThat(seventh.statusCode()).isEqualTo(429);
    assertThat(code(seventh)).isEqualTo("QUOTA_EXCEEDED");
    ok(world.manager.browser().get("/api/v1/assessments/" + first));
    assign("business", false, null);
    created(create());
    assertThat(plan(world.manager).path("plan").path("planId").asString()).isEqualTo("business");
  }

  @Test
  void twoRequestsDoNotShareTheLastPlace() throws Exception {
    assign("starter", false, null);
    for (int i = 0; i < 4; i++) {
      created(create());
    }
    try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
      Callable<Integer> work = () -> create().statusCode();
      List<Integer> answers =
          pool.invokeAll(List.of(work, work, work, work)).stream()
              .map(f -> f.resultNow())
              .sorted()
              .toList();
      assertThat(answers).containsExactly(201, 429, 429, 429);
    }
  }

  @Test
  void anEndedPlanStopsOnlyWhatIsNew() throws Exception {
    String open = world.readySds1();
    String made =
        created(report(world.manager, open, "scope_assessment")).path("reportId").asString();
    assign("business", true, null);
    JsonNode trial = plan(world.admin).path("plan");
    assertThat(trial.path("trial").asBoolean()).isTrue();
    assertThat(trial.path("endsOn").asString()).isEqualTo(TODAY.plusDays(29).toString());
    ended();
    assertThat(plan(world.admin).path("plan").path("ended").asBoolean()).isTrue();
    assertThat(code(create())).isEqualTo("PLAN_ENDED");
    assertThat(
            code(
                world
                    .manager
                    .browser()
                    .post(
                        "/api/v1/assessments/" + open + "/agent-runs",
                        "{\"graph\":\"reporting\"}")))
        .isEqualTo("PLAN_ENDED");
    assertThat(
            code(
                world
                    .manager
                    .browser()
                    .post(
                        "/api/v1/assessments/" + open + "/versions",
                        "{\"reason\":\"A new year begins.\"}")))
        .isEqualTo("PLAN_ENDED");
    // Reading, reports, evidence for what is open, and finishing it.
    ok(world.owner.browser().get("/api/v1/reports/" + made));
    assertThat(
            world
                .owner
                .browser()
                .download("/api/v1/reports/" + made + "/content?format=pdf")
                .statusCode())
        .isEqualTo(200);
    created(report(world.manager, open, "scope_assessment"));
    assertThat(
            EvidenceFlow.create(world.actor("evidence_contributor"), open, "SDS-1.1").statusCode())
        .isEqualTo(201);
    ok(AssessmentWorld.complete(world.manager, open));
  }

  // ---------- Who gives a plan ----------

  @Test
  void twoOperatorsGiveAPlanAndOneTrial() {
    HttpResponse<String> asked = ask(one, "starter", 1, true, null);
    String request = Json.read(asked.body()).path("reviewId").asString();
    assertThat(code(Operators.decide(one, request, "approve"))).isEqualTo("SOD_VIOLATION");
    Operator pack = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    assertThat(
            pack.browser()
                .post("/api/v1/admin/tenants/" + world.tenant.id() + "/plan-assignments", "{}")
                .statusCode())
        .isEqualTo(403);
    ok(Operators.decide(two, request, "approve"));
    assertThat(code(ask(one, "business", 1, true, null))).isEqualTo("TRIAL_USED");
    assertThat(code(ask(one, "business", 9, false, null))).isEqualTo("UNKNOWN_PLAN");
    assertThat(code(ask(one, "business", 1, false, TODAY.minusDays(1).toString())))
        .isEqualTo("INVALID_END");
    JsonNode plans = ok(one.browser().get("/api/v1/admin/plans"));
    OpenApiSchemas.assertValidResponse("adminListPlans", "200", plans);
    assertThat(plans.path("items").size()).isGreaterThanOrEqualTo(2);
  }

  // ---------- Closed months ----------

  @Test
  void anEndedMonthIsClosedOnceAndNeverChanges() throws Exception {
    assign("starter", false, null);
    YearMonth twoAgo = YearMonth.from(TODAY.minusDays(1)).minusMonths(2);
    replica(
        "UPDATE psc.subscription SET starts_at = '"
            + twoAgo.atDay(1)
            + "T00:00:00Z' WHERE tenant_id = '"
            + world.tenant.id()
            + "'; UPDATE psc.standard_booking SET booked_at = '"
            + twoAgo.plusMonths(1).atDay(1)
            + "T00:00:00Z' WHERE tenant_id = '"
            + world.tenant.id()
            + "'");
    statements.close();
    JsonNode items = closed(world.admin);
    assertThat(items.valueStream().map(s -> s.path("content").path("period").asString()))
        .containsExactly(twoAgo.plusMonths(1).toString(), twoAgo.toString());
    assertThat(items.get(1).path("content").path("totalCents").asLong()).isEqualTo(19900);
    assertThat(items.get(0).path("content").path("totalCents").asLong()).isEqualTo(19900 + 9900);
    assertThat(items.get(0).path("content").path("note").asString()).contains("not an invoice");
    statements.close();
    assertThat(closed(world.admin)).isEqualTo(items);
    // Another plan later changes nothing about it.
    assign("business", false, null);
    statements.close();
    assertThat(closed(world.admin)).isEqualTo(items);
    String id = items.get(0).path("statementId").asString();
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.billing_statement SET total_cents = 1 WHERE id = ?::uuid", id))
        .hasStackTraceContaining("psc:append_only");
    assertThatThrownBy(
            () -> Fixtures.exec("DELETE FROM psc.billing_statement WHERE id = ?::uuid", id))
        .hasStackTraceContaining("psc:append_only");
    // The database adds up the lines itself and closes no running month.
    for (String wrong :
        List.of(
            "date_trunc('month', now(), 'UTC')::date, 'USD', 0, '{\"lines\":[]}'",
            "'2020-01-01'::date, 'USD', 5, '{\"lines\":[{\"amountCents\":4}]}'")) {
      assertThatThrownBy(() ->
              Fixtures.exec(
                  "INSERT INTO psc.billing_statement (id, tenant_id, period, currency, total_cents,"
                      + " content, content_sha256) SELECT gen_random_uuid(), ?, x.p, x.c, x.t, x.j,"
                      + " encode(sha256(convert_to(x.j, 'UTF8')), 'hex') FROM (SELECT "
                      + wrong
                      + ") AS x (p, c, t, j)",
                  world.tenant.id()))
          .hasStackTraceContaining("psc:billing_statement_invalid");
    }
  }

  @Test
  void onlyTheRightPeopleOfTheCompanySeeThem() throws Exception {
    assign("starter", false, null);
    for (Actor other : List.of(world.assessor, world.owner)) {
      assertThat(other.browser().get("/api/v1/plan").statusCode()).isEqualTo(403);
    }
    assertThat(world.manager.browser().get("/api/v1/statements").statusCode()).isEqualTo(403);
    for (long day : List.of(Long.MAX_VALUE, -1L)) {
      assertThat(
              code(
                  world
                      .admin
                      .browser()
                      .get(
                          "/api/v1/statements?cursor="
                              + com.psc.core.shared.web.Cursors.encode(Long.toString(day)))))
          .isEqualTo("INVALID_CURSOR");
    }
    Fixtures.scopeToProducts(world.manager2.userId(), world.productId);
    assertThat(world.manager2.browser().get("/api/v1/plan").statusCode()).isIn(403, 404);
    AssessmentWorld stranger = new AssessmentWorld(port, artifacts, "sds-1");
    assertThat(plan(stranger.admin).path("plan").isNull()).isTrue();
  }

  @Test
  void aRemovedStandardStopsOnlyNewAssessments() {
    String open = world.createAssessment(world.manager);
    Fixtures.exec("DELETE FROM psc.pack_entitlement WHERE tenant_id = ?", world.tenant.id());
    assertThat(create().statusCode()).isIn(403, 404, 409, 422);
    ok(world.manager.browser().get("/api/v1/assessments/" + open));
    created(report(world.manager, open, "scope_assessment"));
    assertThat(plan(world.admin).path("standards")).isEmpty();
  }
}
