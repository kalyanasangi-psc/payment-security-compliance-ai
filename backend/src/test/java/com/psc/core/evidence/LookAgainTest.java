package com.psc.core.evidence;

import static com.psc.core.evidence.LinkedWorld.KEYREV;
import static com.psc.core.evidence.LinkedWorld.LOG;
import static com.psc.core.evidence.LinkedWorld.OPERATOR;
import static com.psc.core.evidence.LinkedWorld.json;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.internal.LookAgainRuns;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.ReleaseGate;
import com.psc.pack.validate.PackContent;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** What needs another look (V39, ADR-0035): each cause once, and no result ever changes. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class LookAgainTest extends IntegrationTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private LookAgainRuns runs;

  @TempDir Path artifacts;

  private LinkedWorld w;

  @BeforeEach
  void setUp() throws Exception {
    w = new LinkedWorld(port, artifacts).linked();
  }

  private JsonNode hints(Actor by, String assessment) {
    JsonNode list = ok(by.browser().get("/api/v1/assessments/" + assessment + "/look-again"));
    OpenApiSchemas.assertValid("LookAgainList", list);
    return list.path("items");
  }

  private List<String> causes(String assessment) {
    return hints(w.world.assessor, assessment)
        .valueStream()
        .map(h -> h.path("cause").asString())
        .toList();
  }

  private void answer(UUID evidence, String assessment, String definition, LocalDate date) {
    boolean log = definition.equals(LOG);
    created(
        w.world
            .assessor
            .browser()
            .post(
                "/api/v1/evidence/records/" + evidence + "/readings",
                json(
                    Map.of(
                        "evidenceVersion",
                        1,
                        "definitionId",
                        definition,
                        "evidenceDate",
                        date.toString(),
                        "procedureTypes",
                        List.of(log ? "configuration_evidence" : "document_review"),
                        "answers",
                        log ? Map.of("retention_days", 400) : Map.of("performed", true),
                        "assessmentId",
                        assessment))));
  }

  private void performed(UUID evidence, boolean yes) {
    created(
        w.world
            .assessor
            .browser()
            .post(
                "/api/v1/evidence/records/" + evidence + "/readings",
                json(
                    Map.of(
                        "evidenceVersion",
                        1,
                        "definitionId",
                        KEYREV,
                        "evidenceDate",
                        TODAY.toString(),
                        "procedureTypes",
                        List.of("document_review"),
                        "answers",
                        Map.of("performed", yes),
                        "assessmentId",
                        w.one))));
  }

  private JsonNode accepted(UUID evidence) {
    return ok(
        LinkedWorld.decide(
            w.world.assessor, created(w.offer(w.world.manager, evidence, 1)), true, true, null));
  }

  private long toldAbout(Actor person, String assessment) {
    return ok(person.browser().get("/api/v1/notifications"))
        .path("items")
        .valueStream()
        .filter(n ->
            n.path("kind").asString().equals("look_again")
                && n.path("subjectId").asString().equals(assessment))
        .count();
  }

  @Test
  void evidenceOlderThanItsStandardAllowsIsNamedOnceAndOnlyThere() {
    UUID evidence = w.evidence(intake);
    accepted(evidence);
    // The same file and date: within the 365 days of one standard, not the 90 of the other.
    answer(evidence, w.one, KEYREV, TODAY.minusDays(100));
    answer(evidence, w.other, LOG, TODAY.minusDays(100));
    JsonNode before = requirement(w.world.manager, w.other, "SDS2-LG-1");
    runs.aDayLater();
    assertThat(causes(w.one)).isEmpty();
    JsonNode hint = hints(w.world.assessor, w.other).get(0);
    assertThat(hint.path("cause").asString()).isEqualTo("evidence_expired");
    assertThat(hint.path("requirementIds").get(0).asString()).isEqualTo("SDS2-LG-1");
    assertThat(toldAbout(w.world.assessor, w.other)).isEqualTo(1);
    assertThat(toldAbout(w.world.manager, w.other)).isEqualTo(1);
    assertThat(toldAbout(w.world.assessor, w.one)).isZero();
    // Another day: the same hint, and nobody is told again.
    runs.aDayLater();
    assertThat(causes(w.other)).containsExactly("evidence_expired");
    assertThat(toldAbout(w.world.assessor, w.other)).isEqualTo(1);
    assertThat(requirement(w.world.manager, w.other, "SDS2-LG-1"))
        .as("a hint changes no result")
        .isEqualTo(before);
    // Newer answers settle it.
    answer(evidence, w.other, LOG, TODAY);
    assertThat(causes(w.other)).isEmpty();
    // They get old too: that is news again, although the evidence is the same.
    answer(evidence, w.other, LOG, TODAY.minusDays(95));
    runs.aDayLater();
    assertThat(causes(w.other)).containsExactly("evidence_expired");
    assertThat(
            Fixtures.text(
                "SELECT count(*)::text FROM psc.look_again WHERE assessment_id = ?::uuid", w.other))
        .isEqualTo("2");
  }

  @Test
  void aBrokenNewVersionOfTheStandardHidesNoOtherCause() throws Exception {
    PackContent broken = PackFixtures.withVersion(w.second, "1.3.0");
    w.world.operator.install(
        broken.packId(), broken.packVersion(), w.world.packs.stage(broken), OPERATOR);
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.requirement SET short_title = 'Altered' WHERE pack_version_id ="
              + " (SELECT id FROM psc.pack_version WHERE pack_id = '"
              + broken.packId()
              + "' AND pack_version = '1.3.0')");
    }
    UUID evidence = w.evidence(intake);
    accepted(evidence);
    answer(evidence, w.other, LOG, TODAY.minusDays(100));
    runs.aDayLater();
    assertThat(causes(w.other)).containsExactly("evidence_expired");
    assertThat(toldAbout(w.world.assessor, w.other)).isEqualTo(1);
  }

  @Test
  void theSameQuestionAnsweredDifferentlyIsNamedUntilTheAnswersAgree() {
    UUID first = w.evidence(intake);
    UUID second = w.evidence(intake);
    performed(first, true);
    assertThat(causes(w.one)).isEmpty();
    performed(second, false);
    JsonNode before = requirement(w.world.manager, w.one, "SDS-1.2");
    runs.aDayLater();
    JsonNode hint = hints(w.world.assessor, w.one).get(0);
    assertThat(causes(w.one)).containsExactly("answers_differ");
    assertThat(hint.path("requirementIds").get(0).asString()).isEqualTo("SDS-1.2");
    assertThat(hint.path("detail").asString()).endsWith("?");
    assertThat(requirement(w.world.manager, w.one, "SDS-1.2"))
        .as("a hint changes no result")
        .isEqualTo(before);
    assertThat(causes(w.other)).isEmpty();
    // A person corrects one of them.
    performed(second, true);
    assertThat(causes(w.one)).isEmpty();
  }

  @Test
  void theLastDayStillCounts() {
    UUID evidence = w.evidence(intake);
    accepted(evidence);
    answer(evidence, w.other, LOG, TODAY.minusDays(90));
    assertThat(causes(w.other)).isEmpty();
    answer(evidence, w.other, LOG, TODAY.minusDays(91));
    assertThat(causes(w.other)).containsExactly("evidence_expired");
  }

  @Test
  void aNewVersionOfTheStandardNamesWhatItChanges() throws Exception {
    PackContent changed =
        PackFixtures.edit(
            PackFixtures.withVersion(w.second, "1.3.0"),
            "evidence-definitions.json",
            d -> {
              for (JsonNode definition : d.path("definitions")) {
                if (definition.path("definitionId").asString().equals(LOG)) {
                  ((ObjectNode) definition).put("validityDays", 30);
                }
              }
              return d;
            });
    w.world.operator.install(
        changed.packId(), changed.packVersion(), w.world.packs.stage(changed), OPERATOR);
    runs.aDayLater();
    JsonNode hint = hints(w.world.assessor, w.other).get(0);
    assertThat(hint.path("cause").asString()).isEqualTo("standard_changed");
    assertThat(hint.path("detail").asString()).isEqualTo("1.3.0");
    assertThat(hint.path("requirementIds").valueStream().map(JsonNode::asString))
        .containsExactly("SDS2-LG-1");
    assertThat(causes(w.one)).isEmpty();
  }

  @Test
  void aClosedAssessmentKeepsItsResultWhenSharedEvidenceEnds() {
    UUID evidence = w.evidence(intake);
    JsonNode offer = accepted(evidence);
    answer(evidence, w.other, LOG, TODAY);
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'approved_readiness', immutable_at = now(),"
            + " closed_reason = 'completed' WHERE assessment_id = ?::uuid",
        w.other);
    JsonNode before = requirement(w.world.manager, w.other, "SDS2-LG-1");
    ok(LinkedWorld.withdraw(w.world.manager, offer));
    runs.deliver();
    assertThat(causes(w.other)).containsExactly("shared_evidence_changed");
    assertThat(toldAbout(w.world.assessor, w.other)).isEqualTo(1);
    assertThat(requirement(w.world.manager, w.other, "SDS2-LG-1")).isEqualTo(before);
    assertThat(
            Fixtures.text(
                "SELECT count(*)::text FROM psc.evidence_mapping m JOIN psc.assessment_version v"
                    + " ON v.id = m.version_id WHERE v.assessment_id = ?::uuid",
                w.other))
        .isEqualTo("1");
  }

  @Test
  void aReplacedFileIsAHintWhereItWasAccepted() {
    UUID evidence = w.evidence(intake);
    accepted(evidence);
    JsonNode replaced = created(EvidenceFlow.replace(w.contributor, w.one, evidence, "SDS-1.2"));
    EvidenceFlow.readable(
        intake,
        w.world.tenant.id(),
        UUID.fromString(replaced.path("uploadId").asString()),
        LinkedWorld.CLEANED);
    runs.deliver();
    assertThat(causes(w.other)).containsExactly("shared_evidence_changed");
    assertThat(causes(w.one)).isEmpty();
  }

  @Test
  void hintsAreForThoseWhoMayReadTheResults() throws Exception {
    String path = "/api/v1/assessments/" + w.one + "/look-again";
    for (Actor by : List.of(w.world.admin, w.contributor)) {
      assertThat(by.browser().get(path).statusCode()).isEqualTo(403);
    }
    assertThat(w.world.actor("readonly_auditor").browser().get(path).statusCode()).isEqualTo(200);
    Actor elsewhere = w.world.actor("internal_assessor");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    Actor stranger = new LinkedWorld(port, artifacts).world.assessor;
    for (Actor by : List.of(elsewhere, stranger)) {
      assertThat(by.browser().get(path).statusCode()).isEqualTo(404);
    }
    // Nobody without access to the product is told either.
    UUID evidence = w.evidence(intake);
    answer(evidence, w.one, KEYREV, TODAY.minusDays(400));
    runs.aDayLater();
    assertThat(toldAbout(w.world.assessor, w.one)).isEqualTo(1);
    assertThat(toldAbout(elsewhere, w.one)).isZero();
    assertThat(toldAbout(stranger, w.one)).isZero();
  }

  /** Answers about another file from before the loss: nobody looked at it again since. */
  @Test
  void olderAnswersDoNotHideWithdrawnEvidence() {
    UUID kept = w.evidence(intake);
    accepted(kept);
    answer(kept, w.other, LOG, TODAY);
    UUID gone = w.evidence(intake);
    JsonNode offer = accepted(gone);
    answer(gone, w.other, LOG, TODAY);
    ok(LinkedWorld.withdraw(w.world.manager, offer));
    assertThat(causes(w.other)).containsExactly("shared_evidence_changed");
    answer(kept, w.other, LOG, TODAY);
    assertThat(causes(w.other)).isEmpty();
    // Closing the assessment brings back nothing that was settled.
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'approved_readiness', immutable_at = now(),"
            + " closed_reason = 'completed' WHERE assessment_id = ?::uuid",
        w.other);
    assertThat(causes(w.other)).isEmpty();
  }
}
