package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.acceptance;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.etag;
import static com.psc.core.support.AssessmentWorld.fact;
import static com.psc.core.support.AssessmentWorld.propose;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.node.ObjectNode;

/**
 * No text a person enters keeps card data or a secret (FR-ING-04). {@code TextFieldsTest} holds the
 * list of all fields; values are invented, new for each run and put together here.
 */
@ExtendWith(OutputCaptureExtension.class)
class StoredTextTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private AssessmentWorld world;
  private final String card = card();
  private final String secret = "Zq" + UUID.randomUUID().toString().substring(0, 13) + "!";
  private final List<String> texts =
      List.of("Paid with " + card, "The password is " + secret, "db password=" + secret);

  @BeforeEach
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-text-packs"), "sds-1");
  }

  @Test
  void namesAreRefused(CapturedOutput output) throws Exception {
    Actor admin = world.admin;
    String org =
        created(admin.browser().post("/api/v1/organizations", "{\"name\":\"Second\"}"))
            .path("organizationId")
            .asString();
    for (String text : texts) {
      refused(admin.browser().post("/api/v1/organizations", json(Map.of("name", text))));
      refused(
          admin
              .browser()
              .post("/api/v1/organizations/" + org + "/products", json(Map.of("name", text))));
      refused(
          admin
              .browser()
              .post(
                  "/api/v1/products/" + world.productId + "/environments",
                  json(Map.of("name", text, "kind", "test"))));
    }
    nothingKept(output);
  }

  @Test
  void reasonsForANewKeyAreRefused(CapturedOutput output) throws Exception {
    Actor person = world.owner;
    for (String text : texts) {
      refused(
          person
              .browser()
              .post("/api/v1/me/step-up-recovery", json(Map.of("reason", text)), Map.of()));
    }
    String id =
        created(
                person
                    .browser()
                    .post("/api/v1/me/step-up-recovery", "{\"reason\":\"Lost\"}", Map.of()))
            .path("recoveryRequestId")
            .asString();
    for (String text : texts) {
      String body =
          json(
              Map.of(
                  "decision",
                  "approve",
                  "outOfBandVerification",
                  Map.of("method", "video_call", "reference", text)));
      String approval =
          world
              .admin
              .key()
              .approve(world.admin.browser(), "decideStepUpRecovery", "recovery_request", id, body);
      refused(
          world
              .admin
              .browser()
              .post(
                  "/api/v1/step-up-recovery-requests/" + id + "/decision",
                  body,
                  Map.of("X-Step-Up-Assertion", approval)));
    }
    assertThat(
            Fixtures.text("SELECT status FROM psc.stepup_recovery_request WHERE id = ?::uuid", id))
        .isEqualTo("pending");
    nothingKept(output);
  }

  @Test
  void reasonsInAnAssessmentAreRefused(CapturedOutput output) throws Exception {
    String id = world.readySds1();
    String fresh = world.createAssessment(world.manager);
    // Names of components allow few characters; a secret with others is refused by that already.
    refused(fact(world.manager, fresh, "component.stores_demo_data", texts.getFirst(), true));
    for (String text : texts) {
      refused(
          world
              .manager
              .browser()
              .post(
                  "/api/v1/assessments",
                  json(
                      Map.of(
                          "environmentId",
                          world.environmentId,
                          "packIds",
                          List.of(world.packId),
                          "name",
                          text))));
      refused(
          world
              .manager
              .browser()
              .post(
                  "/api/v1/assessments/" + fresh + "/lifecycle-transitions",
                  json(Map.of("to", "discovery", "rationale", text)),
                  Map.of("If-Match", etag(world.manager, fresh))));
      refused(
          world
              .manager
              .browser()
              .post("/api/v1/assessments/" + fresh + "/versions", json(Map.of("reason", text))));
      refused(propose(world.assessor, id, "SDS-1.1", "finding", "satisfied", text));
      refused(acceptance(world.assessor2, id, "SDS-1.2", "reject", text));
    }
    nothingKept(output);
  }

  @Test
  void namesOfThingsAreCheckedToo(CapturedOutput output) throws Exception {
    Actor admin = world.admin;
    // An identifier whose digits look like a card number by chance is no reason to refuse.
    String chance = "41111111-1111-4111-8111-111111111111";
    assertThat(
            Passkey.challengeResponse(
                    admin.browser(), "grantMembership", "memberships", chance, "{}")
                .statusCode())
        .isEqualTo(201);
    String invited = invitation("person-" + chance + "@example.test");
    assertThat(grant(admin, invited).statusCode()).isEqualTo(201);
    refused(
        Passkey.challengeResponse(admin.browser(), "grantMembership", "memberships", card, "{}"));
    refused(Passkey.challengeResponse(admin.browser(), "grantMembership", card, "new", "{}"));
    refused(grant(admin, invitation(card + "@example.test")));
    String id = world.createAssessment(world.manager);
    ObjectNode body =
        (ObjectNode)
            Passkey.json().readTree(EvidenceFlow.body(id, List.of("SDS-1.1"), EvidenceFlow.SIZE));
    body.put("contentType", "application/" + card);
    refused(world.manager.browser().post("/api/v1/evidence/uploads", body.toString()));
    nothingKept(output);
  }

  private static String invitation(String email) {
    return json(
        Map.of(
            "email",
            email,
            "kind",
            "member",
            "roles",
            List.of("readonly_auditor"),
            "validTo",
            java.time.Instant.now().plusSeconds(86_400).toString()));
  }

  private static HttpResponse<String> grant(Actor admin, String body) {
    String assertion =
        admin.key().approve(admin.browser(), "grantMembership", "memberships", "new", body);
    return admin
        .browser()
        .post("/api/v1/memberships", body, Map.of("X-Step-Up-Assertion", assertion));
  }

  @Test
  void aFileNameIsKeptWithoutTheValue(CapturedOutput output) throws Exception {
    String id = world.createAssessment(world.manager);
    List<String> names = new ArrayList<>(texts);
    names.add("scan " + card.substring(0, 8) + "%20" + card.substring(8) + ".pdf");
    for (String name : names) {
      ObjectNode body =
          (ObjectNode)
              Passkey.json().readTree(EvidenceFlow.body(id, List.of("SDS-1.1"), EvidenceFlow.SIZE));
      body.put("fileName", name);
      String upload =
          created(world.manager.browser().post("/api/v1/evidence/uploads", body.toString()))
              .path("uploadId")
              .asString();
      assertThat(
              Fixtures.text(
                  "SELECT row_to_json(u)::text FROM psc.evidence_upload u WHERE id = ?::uuid",
                  upload))
          .contains("[REDACTED:");
    }
    nothingKept(output);
  }

  private static String json(Map<String, ?> body) {
    return Passkey.json().writeValueAsString(body);
  }

  private void refused(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(Json.read(response.body()).path("violations").get(0).path("code").asString())
        .isEqualTo("TEXT_PROHIBITED_DATA");
    assertThat(response.body()).doesNotContain(card).doesNotContain(secret);
  }

  /** Neither value is anywhere: not in one table and not in the log. */
  private void nothingKept(CapturedOutput output) throws Exception {
    assertThat(output.getAll()).doesNotContain(card).doesNotContain(secret);
    int searched = 0;
    try (var c = Fixtures.superuser();
        var tables = c.createStatement();
        ResultSet names =
            tables.executeQuery(
                "SELECT quote_ident(table_name) FROM information_schema.tables"
                    + " WHERE table_schema = 'psc' AND table_type = 'BASE TABLE'")) {
      while (names.next()) {
        try (var s =
            c.prepareStatement(
                "SELECT count(*) FROM psc."
                    + names.getString(1)
                    + " t WHERE position(? in t::text) > 0 OR position(? in t::text) > 0")) {
          s.setString(1, card);
          s.setString(2, secret);
          try (ResultSet found = s.executeQuery()) {
            found.next();
            assertThat(found.getInt(1)).as(names.getString(1)).isZero();
          }
        }
        searched++;
      }
    }
    assertThat(searched).isGreaterThan(40);
  }

  /** A number of a test range with a valid check digit. */
  private static String card() {
    String body = "411111" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L);
    int sum = 0;
    for (int i = 0; i < 15; i++) {
      int d = body.charAt(14 - i) - '0';
      d = i % 2 == 0 ? d * 2 : d;
      sum += d > 9 ? d - 9 : d;
    }
    return body + (10 - sum % 10) % 10;
  }
}
