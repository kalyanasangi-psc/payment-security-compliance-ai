package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.EvidenceIntake.RejectionStage;
import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.shared.web.Cursors;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** {@code listUploads}: content, paging, scope and what a contributor sees. Synthetic data only. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class UploadListTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
  }

  private HttpResponse<String> get(Actor by, String query) {
    return by.browser().get("/api/v1/assessments/" + assessmentId + "/evidence-uploads" + query);
  }

  private JsonNode list(Actor by, String query) {
    JsonNode page = ok(get(by, query));
    OpenApiSchemas.assertValidResponse("listUploads", "200", page);
    return page;
  }

  private static List<String> ids(JsonNode page) {
    List<String> ids = new ArrayList<>();
    page.path("items").forEach(item -> ids.add(item.path("uploadId").asString()));
    return ids;
  }

  @Test
  void showsStageReasonAndEvidenceNewestFirst() {
    UUID accepted = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1", "SDS-1.2");
    EvidenceFlow.toParsed(intake, accepted);
    intake.accepted(accepted, EvidenceFlow.cleaned(world.tenant.id(), accepted));
    UUID rejected = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    intake.received(rejected, EvidenceFlow.sha256("r"), EvidenceFlow.SIZE);
    intake.scanned(rejected, "scanner-1.0.0", Verdict.REJECTED, "malware_detected");
    UUID failed = EvidenceFlow.upload(world.admin, assessmentId, "SDS-1.1");
    intake.received(failed, EvidenceFlow.sha256("f"), EvidenceFlow.SIZE);
    intake.failed(failed, RejectionStage.SCAN, "scan_error", false);

    JsonNode page = list(world.manager, "");
    assertThat(ids(page))
        .containsExactly(failed.toString(), rejected.toString(), accepted.toString());
    assertThat(page.path("nextCursor").isNull()).isTrue();
    JsonNode first = page.path("items").get(0);
    assertThat(first.path("stage").asString()).isEqualTo("failed");
    assertThat(first.path("reason").asString()).isEqualTo("scan_error");
    assertThat(first.path("uploadedByMe").asBoolean()).isFalse();
    JsonNode second = page.path("items").get(1);
    assertThat(second.path("reason").asString()).isEqualTo("malware_detected");
    assertThat(second.path("fileName").isNull()).isTrue();
    JsonNode third = page.path("items").get(2);
    assertThat(third.path("stage").asString()).isEqualTo("accepted");
    assertThat(third.path("fileName").asString()).isEqualTo("firewall-review.pdf");
    assertThat(third.path("requirementIds").size()).isEqualTo(2);
    assertThat(third.path("uploadedByMe").asBoolean()).isTrue();
    ok(
        world
            .manager
            .browser()
            .get("/api/v1/evidence/records/" + third.path("evidenceId").asString()));
  }

  @Test
  void pagesNeitherRepeatNorSkipEvenAtTheSameMoment() {
    List<String> all = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      all.add(EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1").toString());
    }
    List<String> seen = new ArrayList<>();
    String query = "?limit=2";
    for (int page = 0; page < 3; page++) {
      JsonNode body = list(world.manager, query);
      seen.addAll(ids(body));
      query = "?limit=2&cursor=" + body.path("nextCursor").asString();
    }
    assertThat(seen).containsExactlyElementsOf(all.reversed());
    // A time that Java reads and PostgreSQL does not.
    String farAway = Cursors.encode("+300000-01-01T00:00:00Z|" + UUID.randomUUID());
    for (String bad :
        List.of("?cursor=eA", "?cursor=!", "?limit=0", "?cursor=MjAyNnx4", "?cursor=" + farAway)) {
      assertThat(get(world.manager, bad).statusCode()).as(bad).isEqualTo(400);
    }
  }

  @Test
  void aContributorSeesOnlyTheirOwnUploads() {
    Actor contributor = world.actor("evidence_contributor");
    Actor both = world.actor("evidence_contributor", "readonly_auditor");
    UUID theirs = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    UUID own = EvidenceFlow.upload(contributor, assessmentId, "SDS-1.1");
    assertThat(ids(list(contributor, ""))).containsExactly(own.toString());
    assertThat(ids(list(both, ""))).containsExactly(own.toString(), theirs.toString());
    assertThat(ids(list(world.actor("readonly_auditor"), ""))).hasSize(2);
  }

  @Test
  void anotherCompanyAndAnotherProductGetNotFound() {
    EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    Actor stranger =
        new Actor(Users.signIn(port, Fixtures.tenant("evl"), "org_admin").browser(), null, null);
    assertThat(get(stranger, "").statusCode()).isEqualTo(404);
    Actor scoped = world.actor("compliance_manager");
    Fixtures.scopeToProducts(scoped.userId(), UUID.randomUUID().toString());
    assertThat(get(scoped, "").statusCode()).isEqualTo(404);
    // Another assessment of the same company has its own list.
    String other = world.createAssessment(world.manager);
    JsonNode page =
        ok(world.manager.browser().get("/api/v1/assessments/" + other + "/evidence-uploads"));
    assertThat(ids(page)).isEmpty();
  }
}
