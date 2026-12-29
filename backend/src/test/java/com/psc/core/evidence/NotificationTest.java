package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.EvidenceIntake.RejectionStage;
import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Notices and emails (V32, FR-NOT-01/03): who is told what, and what they never say. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class NotificationTest extends IntegrationTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Value("${psc.notification.email.local-directory}")
  private Path mails;

  @Autowired private EvidenceIntake intake;
  @Autowired private NotificationRuns runs;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor contributor;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    contributor = world.actor("evidence_contributor");
  }

  // ---------- Steps ----------

  private static String json(Object body) {
    return Passkey.json().writeValueAsString(body);
  }

  private String ask(Actor by, Actor owner, LocalDate due) {
    HttpResponse<String> response =
        by.browser()
            .post(
                "/api/v1/assessments/" + assessmentId + "/evidence-requests",
                json(
                    Map.of(
                        "definitionId", "SDS-EV-ENC",
                        "ownerUserId", owner.userId().toString(),
                        "dueDate", due.toString())));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body()).path("evidenceRequestId").asString();
  }

  private void change(String request, Map<String, Object> changes) {
    String etag =
        ok(world
                .manager
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/evidence-requests"))
            .path("items")
            .get(0)
            .path("etag")
            .asString();
    ok(world.manager.browser().patch("/api/v1/evidence-requests/" + request, json(changes), etag));
  }

  /** What the person sees, as {@code kind:subject}, newest first. */
  private List<String> told(Actor person) {
    return notices(person)
        .valueStream()
        .map(n -> n.path("kind").asString() + ":" + n.path("subjectId").asString())
        .toList();
  }

  private JsonNode notices(Actor person) {
    JsonNode page = ok(person.browser().get("/api/v1/notifications"));
    OpenApiSchemas.assertValidResponse("listNotifications", "200", page);
    return page.path("items");
  }

  private static int unread(Actor person) {
    JsonNode body = ok(person.browser().get("/api/v1/notifications/unread"));
    OpenApiSchemas.assertValidResponse("countUnreadNotifications", "200", body);
    return body.path("count").asInt();
  }

  private static HttpResponse<String> put(Actor by, String path) {
    return by.browser().put(path, "");
  }

  private String address(Actor person) {
    return Fixtures.text("SELECT email FROM psc.app_user WHERE id = ?", person.userId());
  }

  private List<String> mailsTo(String address) throws Exception {
    runs.emails();
    if (!Files.isDirectory(mails)) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(mails)) {
      return files
          .filter(f -> f.toString().endsWith(".txt"))
          .map(NotificationTest::read)
          .filter(m -> m.startsWith("To: " + address + "\n"))
          .toList();
    }
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static void age(String table, String id, int days) {
    // The creation time never changes by itself: without triggers, on this connection only.
    try (Connection c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.executeUpdate(
          "UPDATE psc."
              + table
              + " SET created_at = created_at - interval '"
              + days
              + " days' WHERE id = '"
              + UUID.fromString(id)
              + "'");
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------- Who is told ----------

  @Test
  void whoeverIsAskedForEvidenceIsToldOnceAndNobodyElse() throws Exception {
    String request = ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    assertThat(told(contributor)).containsExactly("evidence_requested:" + request);
    assertThat(told(world.manager)).isEmpty();
    assertThat(told(world.owner)).isEmpty();
    JsonNode notice = notices(contributor).get(0);
    assertThat(notice.path("text").asString()).startsWith("You were asked for evidence");
    assertThat(notice.path("assessmentId").asString()).isEqualTo(assessmentId);

    // The same event again, as after a crash before the ledger: still one notice.
    UUID event =
        Fixtures.uuid(
            "SELECT id FROM psc.outbox_event WHERE event_type = 'evidence_request.assigned'"
                + " AND subject_id = ?",
            request);
    Fixtures.exec("DELETE FROM psc.consumed_event WHERE event_id = ?", event);
    Fixtures.exec("UPDATE psc.outbox_event SET relayed_at = NULL WHERE id = ?", event);
    runs.events();
    assertThat(told(contributor)).hasSize(1);

    assertThat(unread(contributor)).isEqualTo(1);
    String path = "/api/v1/notifications/" + notice.path("notificationId").asString() + "/read";
    assertThat(put(world.manager, path).statusCode()).as("not theirs").isEqualTo(404);
    assertThat(unread(contributor)).isEqualTo(1);
    assertThat(put(contributor, path).statusCode()).isEqualTo(204);
    assertThat(put(contributor, path).statusCode()).as("again").isEqualTo(204);
    assertThat(unread(contributor)).isZero();
    assertThat(notices(contributor).get(0).path("read").asBoolean()).isTrue();
  }

  @Test
  void nobodyIsToldWhatTheyDidThemselves() {
    ask(world.manager, world.manager, TODAY.plusDays(30));
    runs.events();
    assertThat(told(world.manager)).isEmpty();
  }

  @Test
  void aNoticeGoesWithWhatItIsAbout() {
    String request = ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    assertThat(unread(contributor)).isEqualTo(1);
    // Given to somebody else: the first person's notice goes, the second is told.
    change(request, Map.of("ownerUserId", world.owner.userId().toString()));
    runs.events();
    assertThat(told(contributor)).isEmpty();
    assertThat(unread(contributor)).isZero();
    assertThat(told(world.owner)).containsExactly("evidence_requested:" + request);
    // Access to the product taken away.
    Fixtures.scopeToProducts(world.owner.userId(), UUID.randomUUID().toString());
    assertThat(told(world.owner)).isEmpty();
    assertThat(unread(world.owner)).isZero();
  }

  @Test
  void whoeverLostAccessBeforeTheNoticeIsNotTold() throws Exception {
    String request = ask(world.manager, contributor, TODAY.plusDays(30));
    Fixtures.scopeToProducts(contributor.userId(), UUID.randomUUID().toString());
    runs.events();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.notification WHERE subject_id = ?",
                UUID.fromString(request)))
        .isZero();
    assertThat(mailsTo(address(contributor))).isEmpty();
  }

  @Test
  void reviewersAreToldUntilSomebodyDecidesAndTheRequesterAfterwards() {
    move(world.manager, assessmentId, "discovery", "profile_confirmation");
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation'",
            assessmentId);
    runs.events();
    assertThat(told(world.owner)).contains("review_waiting:" + review);
    assertThat(told(world.manager)).as("asked for it").isEmpty();
    assertThat(told(contributor)).as("may not decide").isEmpty();

    assertThat(decide(world.owner, review, "approve").statusCode()).isEqualTo(200);
    runs.events();
    assertThat(told(world.owner)).doesNotContain("review_waiting:" + review);
    assertThat(told(world.manager)).contains("review_decided:" + review);
  }

  @Test
  void aRefusedFileIsToldToWhoeverUploadedItWithoutNameOrReason() {
    UUID upload = EvidenceFlow.upload(contributor, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, upload);
    intake.rejected(upload, RejectionStage.DLP, "prohibited_data", null);
    runs.events();
    assertThat(told(contributor)).containsExactly("file_refused:" + upload);
    assertThat(notices(contributor).toString())
        .contains("(requirement SDS-1.1)")
        .doesNotContain("firewall-review", "prohibited");
    assertThat(told(world.manager)).isEmpty();
  }

  @Test
  void anotherCompanyNeverSeesOrSwitchesANotice() throws Exception {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    String notice = notices(contributor).get(0).path("notificationId").asString();
    AssessmentWorld other = new AssessmentWorld(port, artifacts.resolve("b"), "sds-1");
    assertThat(told(other.manager)).isEmpty();
    assertThat(put(other.manager, "/api/v1/notifications/" + notice + "/read").statusCode())
        .isEqualTo(404);
    assertThat(put(other.manager, "/api/v1/notifications/read").statusCode()).isEqualTo(204);
    assertThat(unread(contributor)).isEqualTo(1);
    assertThat(put(contributor, "/api/v1/notifications/read").statusCode()).isEqualTo(204);
    assertThat(unread(contributor)).isZero();
  }

  /** The database limits a reader to their own rows, whatever Core asks for. */
  @Test
  void theDatabaseShowsAPersonOnlyTheirOwnNotices() throws Exception {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    assertThat(visibleRows(contributor.userId().toString())).isEqualTo(1);
    assertThat(visibleRows(world.manager.userId().toString())).isZero();
    assertThat(visibleRows("")).as("without a person").isZero();
  }

  private long visibleRows(String user) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (var s =
          c.prepareStatement(
              "SELECT set_config('app.tenant_id', ?, true), set_config('app.user_id', ?, true)")) {
        s.setString(1, world.tenant.id().toString());
        s.setString(2, user);
        s.execute();
      }
      try (ResultSet rs =
          c.createStatement().executeQuery("SELECT count(*) FROM psc.notification")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  // ---------- Reminders ----------

  @Test
  void whatIsDueIsToldOncePerStage() {
    String request = ask(world.manager, contributor, TODAY.plusDays(2));
    runs.reminders();
    runs.events();
    assertThat(told(contributor)).as("asked today").hasSize(1);

    age("evidence_request", request, 2);
    runs.reminders();
    runs.reminders();
    runs.events();
    assertThat(told(contributor))
        .containsExactlyInAnyOrder("evidence_requested:" + request, "due_soon:" + request);

    Fixtures.exec(
        "UPDATE psc.evidence_request SET due_date = ?::date, row_version = row_version + 1"
            + " WHERE id = ?",
        TODAY.minusDays(1).toString(),
        UUID.fromString(request));
    runs.reminders();
    runs.reminders();
    runs.events();
    assertThat(told(contributor)).contains("overdue:" + request).hasSize(3);
    // Whoever takes it over is reminded too.
    change(request, Map.of("ownerUserId", world.owner.userId().toString()));
    runs.reminders();
    runs.events();
    assertThat(told(world.owner))
        .containsExactlyInAnyOrder("evidence_requested:" + request, "overdue:" + request);
    assertThat(told(world.manager)).isEmpty();
  }

  @Test
  void nothingIsDueOnAClosedVersionOrWhenItIsBlocked() {
    String request = ask(world.manager, contributor, TODAY.plusDays(1));
    age("evidence_request", request, 2);
    change(request, Map.of("status", "blocked", "blockedReason", "Waiting for the vendor"));
    runs.reminders();
    runs.events();
    assertThat(told(contributor)).containsExactly("evidence_requested:" + request);
  }

  // ---------- Emails ----------

  @Test
  void anEmailSaysNothingAboutTheSubjectAndCanBeSwitchedOff() throws Exception {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    List<String> first = mailsTo(address(contributor));
    assertThat(first).hasSize(1);
    assertThat(first.get(0))
        .contains("Subject: You were asked for evidence\n")
        .contains("http://localhost:5173/notifications")
        .doesNotContain("SDS", "Readiness", assessmentId);

    JsonNode before = ok(contributor.browser().get("/api/v1/notification-preferences"));
    OpenApiSchemas.assertValidResponse("getNotificationPreferences", "200", before);
    JsonNode after =
        ok(
            contributor
                .browser()
                .patch(
                    "/api/v1/notification-preferences",
                    "{\"email\":{\"file_refused\":false}}",
                    "*"));
    assertThat(email(after, "file_refused")).isFalse();
    assertThat(email(after, "due_soon")).isTrue();
    UUID upload = EvidenceFlow.upload(contributor, assessmentId, "SDS-1.1");
    intake.failed(upload, RejectionStage.SCAN, "scanner_unavailable", false);
    runs.events();
    assertThat(told(contributor)).contains("file_refused:" + upload);
    assertThat(mailsTo(address(contributor))).hasSize(1);

    // Security emails, unknown kinds and nonsense cannot be switched.
    for (String kind : List.of("key_suspended", "recovery_requested", "invitation", "nothing")) {
      assertThat(
              contributor
                  .browser()
                  .patch(
                      "/api/v1/notification-preferences",
                      "{\"email\":{\"" + kind + "\":false}}",
                      "*")
                  .statusCode())
          .as(kind)
          .isEqualTo(400);
    }
  }

  private static boolean email(JsonNode preferences, String kind) {
    return preferences
        .path("items")
        .valueStream()
        .filter(p -> p.path("kind").asString().equals(kind))
        .findFirst()
        .orElseThrow()
        .path("email")
        .asBoolean();
  }

  @Test
  void manyNoticesOfAKindAreOneEmail() throws Exception {
    for (int i = 0; i < 3; i++) {
      UUID upload = EvidenceFlow.upload(contributor, assessmentId, "SDS-1.1");
      intake.failed(upload, RejectionStage.SCAN, "scanner_unavailable", false);
    }
    runs.events();
    assertThat(told(contributor)).hasSize(3);
    assertThat(mailsTo(address(contributor))).hasSize(1);
  }

  @Test
  void aRecoveryRequestIsToldToTheAdministratorsWhileItWaits() throws Exception {
    HttpResponse<String> asked =
        contributor
            .browser()
            .post("/api/v1/me/step-up-recovery", "{\"reason\":\"Lost my key\"}", Map.of());
    String id = Json.read(asked.body()).path("recoveryRequestId").asString();
    Actor limited = world.actor("org_admin");
    Fixtures.scopeToProducts(limited.userId(), world.productId);
    runs.events();
    assertThat(told(world.admin)).containsExactly("recovery_requested:" + id);
    assertThat(told(limited)).isEmpty();
    assertThat(told(world.manager)).isEmpty();
    assertThat(mailsTo(address(world.admin))).hasSize(1);
    JsonNode requests = ok(world.admin.browser().get("/api/v1/step-up-recovery-requests"));
    assertThat(requests.get(0).path("email").asString()).isEqualTo(address(contributor));
    Fixtures.exec(
        "UPDATE psc.stepup_recovery_request SET status = 'rejected', decided_at = now(),"
            + " decided_by = ? WHERE id = ?",
        world.admin.userId(),
        UUID.fromString(id));
    assertThat(told(world.admin)).isEmpty();
  }

  @Test
  void anEmailIsDroppedWhenTheRecipientLeftOrHasNoVerifiedAddress() throws Exception {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    Fixtures.exec(
        "UPDATE psc.app_user SET email_verified_at = NULL WHERE id = ?", contributor.userId());
    assertThat(mailsTo(address(contributor))).isEmpty();
    assertThat(
            Fixtures.text(
                "SELECT status FROM psc.email_outbox WHERE user_id = ?", contributor.userId()))
        .isEqualTo("dropped");
  }

  /** A customer's own sign-in names the address: only its verified domain gets our emails. */
  @Test
  void anAddressOfAnotherDomainGetsNoEmail() throws Exception {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    String victim = "v-" + UUID.randomUUID() + "@bank.example";
    Fixtures.exec("UPDATE psc.app_user SET email = ? WHERE id = ?", victim, contributor.userId());
    assertThat(mailsTo(victim)).isEmpty();
  }

  @Test
  void securityEmailsAndOtherCompaniesDoNotWaitForALongQueue() throws Exception {
    String filler =
        "INSERT INTO psc.email_outbox (id, tenant_id, kind, user_id, next_attempt_at)"
            + " SELECT gen_random_uuid(), ?, 'overdue', ?, now() - interval '1 hour'"
            + " FROM generate_series(1, 300)";
    Fixtures.exec(filler, world.tenant.id(), world.manager.userId());
    AssessmentWorld other = new AssessmentWorld(port, artifacts.resolve("b"), "sds-1");
    String one = "INSERT INTO psc.email_outbox (id, tenant_id, kind, user_id) VALUES (?, ?, ?, ?)";
    UUID urgent = UUID.randomUUID();
    UUID theirs = UUID.randomUUID();
    Fixtures.exec(one, urgent, world.tenant.id(), "key_suspended", world.admin.userId());
    Fixtures.exec(one, theirs, other.tenant.id(), "due_soon", other.manager.userId());
    runs.oneBatchOfEmails();
    for (UUID id : List.of(urgent, theirs)) {
      assertThat(Fixtures.text("SELECT status FROM psc.email_outbox WHERE id = ?", id))
          .isEqualTo("sent");
    }
    Fixtures.exec("DELETE FROM psc.email_outbox WHERE status = 'queued'");
  }

  @Test
  void outdatedNoticesDoNotHideOlderOnes() {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    Fixtures.exec(
        "INSERT INTO psc.notification (id, tenant_id, user_id, kind, subject_kind, subject_id,"
            + " event_id, created_at) SELECT gen_random_uuid(), ?, ?, 'overdue', 'evidence_request',"
            + " gen_random_uuid(), gen_random_uuid(), now() + interval '1 minute'"
            + " FROM generate_series(1, 100)",
        world.tenant.id(),
        contributor.userId());
    assertThat(unread(contributor)).isEqualTo(1);
  }

  @Test
  void oldNoticesAreDeleted() {
    ask(world.manager, contributor, TODAY.plusDays(30));
    runs.events();
    runs.purge();
    assertThat(told(contributor)).hasSize(1);
    Fixtures.exec(
        "UPDATE psc.notification SET created_at = now() - interval '181 days' WHERE user_id = ?",
        contributor.userId());
    runs.purge();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.notification WHERE user_id = ?", contributor.userId()))
        .isZero();
  }
}
