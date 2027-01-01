package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.fact;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.shared.security.EnvelopeEncryptor;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * The chat and the facts of an assessment (V31, ADR-0018 amendment 5): a person declares, the AI
 * only infers, and only what a person confirmed is used by the pack's scope and applicability
 * rules. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CustomerChatTest extends ToolListenerIntegrationTest {

  private static final String STORES = "environment.stores_demo_data";
  private static final String KEYS = "environment.manages_keys";
  private static final String PART = "component.stores_demo_data";
  private static final String CARD = "4111 1111 " + "1111 1111";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private EvidenceIntake intake;
  @Autowired private EnvelopeEncryptor encryptor;

  private AssessmentWorld world;
  private ToolClient ai;
  private String assessment;
  private final List<StartedRun> runs = new ArrayList<>();

  @BeforeAll
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-chat-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @BeforeEach
  void anAssessment() {
    assessment = world.createAssessment(world.manager);
    // The tests share the environment: each starts with the one component, and nothing proposed.
    JsonNode newest = versions().get(0);
    String id = newest.path("architectureVersionId").asString();
    if (newest.path("decision").isNull()) {
      decide(id, "{\"decision\":\"reject\",\"corrections\":\"Left over\"}");
    }
    JsonNode standing =
        ok(world.manager.browser().get("/api/v1/architecture-versions/" + standing()));
    if (standing.path("elements").size() != 1
        || !standing.path("relationships").isEmpty()
        || !standing.path("dataFlows").isEmpty()
        || !standing.path("trustBoundaries").isEmpty()) {
      world.architecture(true, AssessmentWorld.COMPONENT);
    }
  }

  /** The newest version that a person confirmed. */
  private String standing() {
    return versions()
        .valueStream()
        .filter(v -> v.path("confirmed").asBoolean())
        .findFirst()
        .orElseThrow()
        .path("architectureVersionId")
        .asString();
  }

  @AfterEach
  void endTheRuns() {
    runs.forEach(r -> AgentToolSupport.cancelIfActive(world.manager, assessment, r.runId()));
    runs.clear();
  }

  // ---------- Steps ----------

  private StartedRun start(String graph) {
    StartedRun run = AgentToolSupport.start(runtime, world.manager, assessment, graph, null);
    runs.add(run);
    return run;
  }

  private HttpResponse<String> call(StartedRun run, String tool, Object body) {
    return ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
  }

  private JsonNode data(StartedRun run, String tool, Object body) {
    HttpResponse<String> response = call(run, tool, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode data = Json.read(response.body()).path("data");
    AgentToolSupport.assertOutput(tool, data);
    return data;
  }

  private String path(String rest) {
    return "/api/v1/assessments/" + assessment + rest;
  }

  private HttpResponse<String> say(Actor by, String text) {
    return by.browser().post(path("/chat/messages"), json(map("text", text)));
  }

  private String said(Actor by, String text) {
    JsonNode body = created(say(by, text));
    OpenApiSchemas.assertValidResponse("postChatMessage", "201", body);
    return body.path("messageId").asString();
  }

  private JsonNode chat(Actor by) {
    JsonNode chat = ok(by.browser().get(path("/chat/messages")));
    OpenApiSchemas.assertValid("Chat", chat);
    return chat.path("messages");
  }

  private JsonNode facts(Actor by) {
    JsonNode facts = ok(by.browser().get(path("/facts")));
    OpenApiSchemas.assertValid("CustomerFacts", facts);
    return facts;
  }

  private JsonNode known(String fact) {
    for (JsonNode f : facts(world.manager).path("environment")) {
      if (fact.equals(f.path("fact").asString())) {
        return f;
      }
    }
    throw new AssertionError(fact);
  }

  private static Map<String, Object> read(String fact, Object value, String ref, String quote) {
    return map(
        "fact",
        fact,
        "value",
        value,
        "source",
        map("kind", "chat_message", "ref", ref, "quote", quote));
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  // ---------- People ----------

  @Test
  void theChatIsStoredEncryptedAndWithoutCardData() {
    String id = said(world.owner, "We store demo data. Card " + CARD + " is an example.");
    JsonNode message = chat(world.manager).get(0);
    assertThat(message.path("messageId").asString()).isEqualTo(id);
    assertThat(message.path("text").asString())
        .startsWith("We store demo data.")
        .doesNotContain("4111");
    assertThat(message.path("writtenByMe").asBoolean()).isFalse();
    assertThat(Fixtures.text("SELECT dlp_outcome FROM psc.chat_message WHERE id = ?::uuid", id))
        .isEqualTo("redacted");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.chat_message WHERE id = ?::uuid"
                    + " AND position('store demo'::bytea in body) > 0",
                id))
        .isZero();
    // Neither the audit trail nor the stored answers of requests keep any of it.
    for (String table : List.of("audit_event", "idempotency_key")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc."
                      + table
                      + " t WHERE t.tenant_id = ?::uuid AND (t::text LIKE '%store demo data. Card%'"
                      + " OR t::text LIKE '%4111 1111%')",
                  world.tenant.id()))
          .as(table)
          .isZero();
    }
    assertThat(say(world.owner, "   ").statusCode()).isEqualTo(400);
    assertThat(say(world.owner, "x".repeat(8001)).statusCode()).isEqualTo(400);
  }

  @Test
  void anEncodedCardNumberIsNotKeptEither() {
    for (String encoded :
        List.of(
            "4111%201111%201111%201111",
            "4111%25201111%25201111%25201111",
            "4111&#32;1111&#x20;1111&nbsp;1111",
            "%34111111111111111",
            "password%3DHunter2%21xyz")) {
      JsonNode posted = created(say(world.owner, "Our shop uses this link: /pay?c=" + encoded));
      assertThat(posted.path("dlpOutcome").asString()).as(encoded).isEqualTo("redacted");
      JsonNode all = chat(world.manager);
      assertThat(all.get(all.size() - 1).path("text").asString())
          .as(encoded)
          .contains("[REDACTED:")
          .doesNotContain("1111")
          .doesNotContain("Hunter2");
    }
    // Harmless escapes, links and identifiers stay as they were written.
    for (String text :
        List.of(
            "See /docs/key%20rotation?page=2&amp;lang=en for our 100% coverage",
            "Ticket 0f8fad5b-d9cb-469f-a165-70867728950e, version 2.10.4",
            "The PIN policy: see chapter 3%2E2")) {
      JsonNode posted = created(say(world.owner, text));
      assertThat(posted.path("dlpOutcome").asString()).as(text).isEqualTo("clean");
      JsonNode all = chat(world.manager);
      assertThat(all.get(all.size() - 1).path("text").asString()).isEqualTo(text);
    }
  }

  /** Messages from before stay as they are, but such a value goes neither to the AI nor back. */
  @Test
  void theAiGetsNoEncodedValueOfAnOldMessage() {
    String encoded = "4111%201111%201111%201111";
    UUID id = UUID.randomUUID();
    byte[] body =
        encryptor.encrypt(
            ("We store demo data, see /pay?c=" + encoded)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "chat:" + world.tenant.id() + ":" + id);
    Fixtures.exec(
        "WITH who AS MATERIALIZED (SELECT set_config('app.user_id', ?, true) AS id)"
            + " INSERT INTO psc.chat_message (id, tenant_id, version_id, role, body, dlp_outcome,"
            + " author_id) SELECT ?, v.tenant_id, v.id, 'person', ?, 'clean', who.id::uuid"
            + " FROM who, psc.assessment_version v WHERE v.assessment_id = ?::uuid",
        world.owner.userId().toString(),
        id,
        body,
        assessment);

    StartedRun run = start("discovery");
    JsonNode read = data(run, "get_chat_messages", map());
    assertThat(read.path("messages")).hasSize(1);
    assertThat(read.path("messages").get(0).path("text").asString())
        .contains("[REDACTED:")
        .doesNotContain("1111");
    HttpResponse<String> quoted =
        call(run, "save_customer_facts", read(STORES, true, id.toString(), "c=" + encoded));
    assertThat(quoted.statusCode()).isEqualTo(422);
    assertThat(code(quoted)).isEqualTo("GUARDRAIL_REJECTED");
    assertThat(quoted.body()).doesNotContain("%201111");
  }

  @Test
  void aPersonDeclaresCorrectsAndSaysTheyDoNotKnow() {
    JsonNode empty = facts(world.manager);
    assertThat(empty.path("componentsQuestion").asString()).isNotBlank();
    assertThat(empty.path("components")).isEmpty();
    assertThat(known(STORES).path("state").asString()).isEqualTo("missing");

    JsonNode yes = created(fact(world.owner, assessment, STORES, null, true));
    OpenApiSchemas.assertValidResponse("recordCustomerFact", "201", yes);
    assertThat(yes.path("state").asString()).isEqualTo("confirmed");
    assertThat(known(STORES).path("value").asBoolean()).isTrue();
    created(fact(world.manager, assessment, STORES, null, false));
    assertThat(known(STORES).path("value").asBoolean(true)).isFalse();
    assertThat(
            created(fact(world.manager, assessment, STORES, null, null)).path("state").asString())
        .isEqualTo("unknown");

    // Components: known once a person names one, whatever the case of its letters.
    created(fact(world.owner, assessment, PART, "Card vault", true));
    created(fact(world.owner, assessment, PART, "marketing-site", false));
    JsonNode components = facts(world.manager).path("components");
    assertThat(components).hasSize(2);
    assertThat(
            components
                .valueStream()
                .map(c -> c.path("component").asString() + "=" + c.path("scopeResult").asString()))
        .containsExactlyInAnyOrder("Card vault=in_scope", "marketing-site=investigate");
    created(fact(world.owner, assessment, PART, "card VAULT", null));
    assertThat(facts(world.manager).path("components")).hasSize(2);

    // What the pack does not ask, wrong types, and names that are none.
    assertThat(fact(world.owner, assessment, "environment.other", null, true).statusCode())
        .isBetween(400, 422);
    assertThat(fact(world.owner, assessment, STORES, null, 7).statusCode()).isBetween(400, 422);
    assertThat(fact(world.owner, assessment, PART, null, true).statusCode()).isBetween(400, 422);
    assertThat(fact(world.owner, assessment, STORES, "vault", true).statusCode())
        .isBetween(400, 422);
    assertThat(fact(world.owner, assessment, PART, "arn:aws:s3:::x", true).statusCode())
        .isBetween(400, 422);
    assertThat(fact(world.owner, assessment, PART, "db " + CARD, true).statusCode())
        .isBetween(400, 422);
  }

  @Test
  void rolesProductsAndCompaniesAreSeparate() throws Exception {
    said(world.owner, "Hello");
    Actor reader = world.actor("external_assessor");
    assertThat(reader.browser().get(path("/chat/messages")).statusCode()).isEqualTo(200);
    assertThat(world.admin.browser().get(path("/facts")).statusCode()).isEqualTo(403);
    assertThat(say(reader, "Hello").statusCode()).isEqualTo(403);
    assertThat(fact(reader, assessment, STORES, null, true).statusCode()).isEqualTo(403);
    assertThat(say(world.admin, "Hello").statusCode()).isEqualTo(403);

    AssessmentWorld other =
        new AssessmentWorld(port, Files.createTempDirectory("psc-chat-packs"), "sds-1");
    Actor elsewhere = world.actor("product_owner");
    Fixtures.exec(
        "UPDATE psc.membership SET scope = ?::jsonb WHERE user_id = ?",
        "{\"type\":\"products\",\"productIds\":[\"" + UUID.randomUUID() + "\"]}",
        elsewhere.userId());
    for (Actor stranger : List.of(other.manager, elsewhere)) {
      assertThat(stranger.browser().get(path("/chat/messages")).statusCode()).isEqualTo(404);
      assertThat(stranger.browser().get(path("/facts")).statusCode()).isEqualTo(404);
      assertThat(say(stranger, "Hello").statusCode()).isEqualTo(404);
      assertThat(fact(stranger, assessment, STORES, null, true).statusCode()).isEqualTo(404);
    }
    assertThat(chat(world.manager)).hasSize(1);
  }

  // ---------- AI runs ----------

  @Test
  void theAiReadsTheChatAndOnlyInfers() {
    String message = said(world.owner, "We store demo data in the card-db. We rotate keys too.");
    StartedRun run = start("discovery");
    JsonNode read = data(run, "get_chat_messages", map());
    assertThat(read.path("messages").get(0).path("text").asString()).contains("card-db");
    assertThat(read.toString()).doesNotContain("@");
    JsonNode known = data(run, "get_customer_facts", map());
    assertThat(known.path("questions")).hasSize(3);

    Map<String, Object> stores = read(STORES, true, message, "We store demo data");
    assertThat(data(run, "save_customer_facts", stores).path("saved").asBoolean()).isTrue();
    // The label is Core's: the AI cannot declare, and its value is not used by any rule.
    JsonNode shown = known(STORES);
    assertThat(shown.path("state").asString()).isEqualTo("to_confirm");
    assertThat(shown.path("value").isNull()).isTrue();
    assertThat(shown.path("candidates").get(0).path("label").asString()).isEqualTo("ai_inference");
    assertThat(shown.path("candidates").get(0).path("quote").asString())
        .isEqualTo("We store demo data");
    Map<String, Object> labelled = new java.util.LinkedHashMap<>(stores);
    labelled.put("label", "customer_declaration");
    assertThat(call(run, "save_customer_facts", labelled).statusCode()).isEqualTo(400);
    assertThat(data(run, "save_customer_facts", stores).path("saved").asBoolean()).isFalse();

    // Invented words, words of the assistant, and a component nobody named.
    assertThat(
            call(run, "save_customer_facts", read(KEYS, true, message, "We manage keys"))
                .statusCode())
        .isEqualTo(422);
    String own =
        data(run, "post_assistant_message", map("text", "We manage keys, I think."))
            .path("messageId")
            .asString();
    assertThat(
            call(run, "save_customer_facts", read(KEYS, true, own, "We manage keys")).statusCode())
        .isEqualTo(404);
    // Parts of words, a few letters, and characters nobody sees are no quotes.
    for (String quote : List.of("no", "store", "e store demo dat", "We store\u200b demo data")) {
      assertThat(call(run, "save_customer_facts", read(KEYS, false, message, quote)).statusCode())
          .as(quote)
          .isBetween(400, 422);
    }
    Map<String, Object> part = read(PART, true, message, "demo data in the card-db");
    part.put("component", "ard");
    assertThat(call(run, "save_customer_facts", part).statusCode()).isBetween(400, 422);
    part.put("component", "invented-db");
    assertThat(call(run, "save_customer_facts", part).statusCode()).isBetween(400, 422);
    part.put("component", "card-db");
    assertThat(data(run, "save_customer_facts", part).path("saved").asBoolean()).isTrue();

    // A question is asked once, in the pack's words.
    String asked = data(run, "ask_clarification", map("fact", KEYS)).path("questionId").asString();
    assertThat(data(run, "ask_clarification", map("fact", KEYS)).path("questionId").asString())
        .isEqualTo(asked);
    JsonNode question = chat(world.owner).get(2);
    assertThat(question.path("role").asString()).isEqualTo("assistant");
    assertThat(question.path("text").asString())
        .isEqualTo("Does your team manage encryption keys in this environment?");
    assertThat(call(run, "ask_clarification", map("fact", "environment.salary")).statusCode())
        .isBetween(400, 422);

    // A person decides, and what they settled does not come up again.
    created(fact(world.owner, assessment, STORES, null, false));
    assertThat(data(run, "save_customer_facts", stores).path("saved").asBoolean()).isFalse();
    assertThat(known(STORES).path("state").asString()).isEqualTo("confirmed");
    String later = said(world.manager, "Correction: demo data is stored.");
    data(run, "save_customer_facts", read(STORES, true, later, "demo data is stored"));
    JsonNode both = known(STORES);
    assertThat(both.path("state").asString()).isEqualTo("contradiction");
    assertThat(both.path("value").isNull()).isTrue();
    assertThat(both.path("candidates")).hasSize(2);
  }

  @Test
  void theAssistantMakesNoClaimsAndSendsNoLinks() {
    StartedRun run = start("discovery");
    for (String text :
        List.of(
            "See https://attacker.example/x",
            "You are PCI compliant and certified",
            "Card " + CARD)) {
      assertThat(call(run, "post_assistant_message", map("text", text)).statusCode())
          .as(text)
          .isEqualTo(422);
    }
    assertThat(chat(world.manager)).isEmpty();
  }

  @Test
  void aFactMayComeFromAcceptedEvidenceOfTheSameAssessment() {
    UUID evidence =
        AgentEvidence.keyReview(intake, world.tenant.id(), world.owner, assessment, "SDS-1.2");
    StartedRun run = start("discovery");
    Map<String, Object> source =
        map("kind", "evidence", "ref", evidence.toString(), "quote", AgentEvidence.KEY_REVIEW);
    data(run, "save_customer_facts", map("fact", KEYS, "value", true, "source", source));
    JsonNode candidate = known(KEYS).path("candidates").get(0);
    assertThat(candidate.path("evidenceId").asString()).isEqualTo(evidence.toString());
    assertThat(candidate.path("page").asInt()).isEqualTo(1);
    source.put("quote", "Keys are never reviewed");
    assertThat(
            call(run, "save_customer_facts", map("fact", KEYS, "value", false, "source", source))
                .statusCode())
        .isEqualTo(422);

    String mine = assessment;
    String foreign = world.createAssessment(world.manager);
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    assessment = foreign;
    StartedRun second = start("discovery");
    source.put("quote", AgentEvidence.KEY_REVIEW);
    assertThat(
            call(second, "save_customer_facts", map("fact", KEYS, "value", true, "source", source))
                .statusCode())
        .isEqualTo(404);
    endTheRuns();
    assessment = mine;
  }

  // ---------- Rules decide ----------

  /** The component of the recorded architecture needs a decision as well. */
  private void decideComponent() {
    created(
        AssessmentWorld.scope(
            world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It stores the demo data"));
  }

  @Test
  void theAiProposesOnlyWhatTheRulesSayOfConfirmedFacts() {
    created(fact(world.owner, assessment, STORES, null, true));
    created(fact(world.assessor, assessment, KEYS, null, false));
    AgentToolSupport.toScoping(world, assessment);
    created(fact(world.assessor, assessment, PART, "marketing-site", false));
    created(fact(world.owner, assessment, PART, "card-db", true));
    created(fact(world.owner, assessment, PART, "queue", null));
    StartedRun run = start("scoping_applicability");

    assertThat(applicability(run, "SDS-1.1", "not_applicable").statusCode()).isEqualTo(422);
    assertThat(applicability(run, "SDS-1.2", "applicable").statusCode()).isEqualTo(422);
    assertThat(applicability(run, "SDS-1.1", "applicable").statusCode()).isEqualTo(200);
    assertThat(applicability(run, "SDS-1.1", "undetermined").statusCode()).isEqualTo(422);
    HttpResponse<String> pending = applicability(run, "SDS-1.2", "not_applicable");
    assertThat(pending.statusCode()).as(pending.body()).isEqualTo(200);

    assertThat(scope(run, "marketing-site", "in").statusCode()).isEqualTo(422);
    assertThat(scope(run, "card-db", "out").statusCode()).isEqualTo(422);
    HttpResponse<String> unknown = scope(run, "queue", "out");
    assertThat(unknown.statusCode()).isEqualTo(422);
    assertThat(unknown.body()).contains("AI_RESULT_NOT_FROM_RULES");
    assertThat(scope(run, "never-mentioned", "out").statusCode()).isEqualTo(422);
    HttpResponse<String> out = scope(run, "marketing-site", "out");
    assertThat(out.statusCode()).as(out.body()).isEqualTo(200);
    String review = Json.read(out.body()).path("data").path("reviewId").asString();
    JsonNode decided =
        AssessmentWorld.ok(
            world.manager.browser().get("/api/v1/assessments/" + assessment + "/scope-decisions"));
    assertThat(decided.get(0).path("source").asString()).isEqualTo("ai");
    assertThat(
            data(run, "get_customer_facts", map())
                .path("components")
                .valueStream()
                .filter(c -> c.path("decided").asBoolean())
                .map(c -> c.path("component").asString()))
        .containsExactly("marketing-site");

    // Who declared the facts, and who started the run, may not approve what rests on them (G15).
    assertThat(AssessmentWorld.decide(world.assessor, review, "approve").statusCode())
        .isIn(403, 404);
    world.support(assessment, review);
    assertThat(AssessmentWorld.decide(world.assessor2, review, "approve").statusCode())
        .isEqualTo(200);
    String na =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'not_applicable_approval' AND status = 'open'",
            assessment);
    assertThat(AssessmentWorld.decide(world.assessor, na, "approve").statusCode()).isIn(403, 404);
    assertThat(AssessmentWorld.decide(world.assessor2, na, "approve").statusCode()).isEqualTo(200);

    // An approved "not applicable" without its facts stops the assessment as well.
    decideComponent();
    for (String component : List.of("card-db", "queue")) {
      created(
          AssessmentWorld.scope(world.manager, assessment, component, "in", "It stores the data"));
    }
    AssessmentWorld.move(world.manager, assessment, "scope_review", "applicability");
    created(fact(world.manager, assessment, KEYS, null, true));
    HttpResponse<String> stopped =
        AssessmentWorld.transition(world.manager, assessment, "planning");
    assertThat(stopped.statusCode()).isBetween(409, 422);
    assertThat(stopped.body()).contains("LIFECYCLE_FACTS_CHANGED");
    created(fact(world.manager, assessment, KEYS, null, false));
    AssessmentWorld.move(world.manager, assessment, "planning");
  }

  @Test
  void anApprovalNeedsTheFactsTheProposalWasMadeOf() {
    created(fact(world.owner, assessment, KEYS, null, false));
    AgentToolSupport.toScoping(world, assessment);
    created(fact(world.owner, assessment, PART, "vault", false));
    created(fact(world.owner, assessment, PART, "site", false));
    StartedRun run = start("scoping_applicability");
    assertThat(applicability(run, "SDS-1.2", "not_applicable").statusCode()).isEqualTo(200);
    String vault = reviewOf(scope(run, "VAULT", "out"));
    String site = reviewOf(scope(run, "site", "out"));
    String na = openReview("not_applicable_approval");
    assertThat(factsState(vault)).isEqualTo("support_it");
    assertThat(factsState(na)).isEqualTo("support_it");

    created(fact(world.manager, assessment, PART, "vault", true));
    created(fact(world.manager, assessment, KEYS, null, true));
    for (String review : List.of(vault, na)) {
      assertThat(factsState(review)).isEqualTo("no_longer_support_it");
      HttpResponse<String> refused = AssessmentWorld.decide(world.assessor2, review, "approve");
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
      assertThat(code(refused)).isEqualTo("REVIEW_SUBJECT_CHANGED");
      assertThat(AssessmentWorld.decide(world.assessor2, review, "reject").statusCode())
          .isEqualTo(200);
    }
    // What a person rejected is not proposed again by the AI, even if the rules allow it again.
    created(fact(world.manager, assessment, PART, "vault", false));
    assertThat(scope(run, "vault", "out").statusCode()).isEqualTo(409);

    // An approved exclusion loses its basis: the assessment does not go on with it.
    world.support(assessment, site);
    assertThat(AssessmentWorld.decide(world.assessor2, site, "approve").statusCode())
        .isEqualTo(200);
    created(
        AssessmentWorld.scope(
            world.assessor, assessment, "vault", "in", "It stores data after all"));
    decideComponent();
    created(fact(world.manager, assessment, KEYS, null, false)); // as the profile says
    created(fact(world.manager, assessment, PART, "ledger", true));
    HttpResponse<String> ledger = scope(run, "ledger", "in");
    assertThat(ledger.statusCode()).as(ledger.body()).isEqualTo(200);
    AssessmentWorld.move(world.manager, assessment, "scope_review");
    // What the AI put in scope counts only after a person confirmed it.
    HttpResponse<String> alone =
        AssessmentWorld.transition(world.manager, assessment, "applicability");
    assertThat(alone.statusCode()).as(alone.body()).isBetween(409, 422);
    assertThat(alone.body()).contains("LIFECYCLE_AI_SCOPE_UNCONFIRMED", "ledger");
    assertThat(
            Fixtures.text(
                "SELECT psc.lifecycle_condition_holds(tenant_id, id, 'ai_scope_confirmed')::text"
                    + " FROM psc.assessment_version WHERE assessment_id = ?::uuid",
                assessment))
        .isEqualTo("false");
    created(AssessmentWorld.scope(world.manager, assessment, "ledger", "in", "It stores the data"));
    created(fact(world.manager, assessment, PART, "site", true));
    HttpResponse<String> stopped =
        AssessmentWorld.transition(world.manager, assessment, "applicability");
    assertThat(stopped.statusCode()).as(stopped.body()).isBetween(409, 422);
    assertThat(stopped.body()).contains("LIFECYCLE_FACTS_CHANGED");
    created(fact(world.manager, assessment, PART, "site", false));
    AssessmentWorld.move(world.manager, assessment, "applicability");
  }

  @Test
  void whoeverRecordedAFactNeverApprovesWhatFollows() {
    AgentToolSupport.toScoping(world, assessment);
    created(fact(world.assessor2, assessment, KEYS, null, false));
    created(fact(world.assessor2, assessment, PART, "Card vault", false));
    created(fact(world.owner, assessment, PART, "site", false));
    StartedRun run = start("scoping_applicability");
    assertThat(applicability(run, "SDS-1.2", "not_applicable").statusCode()).isEqualTo(200);
    String vault = reviewOf(scope(run, "Card vault", "out"));
    String site = reviewOf(scope(run, "site", "out"));
    // Somebody else says the same again: the first person still contributed.
    created(fact(world.owner, assessment, KEYS, null, false));
    created(fact(world.owner, assessment, PART, "card VAULT", false));
    for (String review : List.of(vault, site, openReview("not_applicable_approval"))) {
      assertThat(AssessmentWorld.decide(world.assessor2, review, "approve").statusCode())
          .isIn(403, 404);
    }
  }

  @Test
  void theReviewerSeesWhenFactsSpeakAgainstAPersonsExclusion() {
    AgentToolSupport.toScoping(world, assessment);
    created(fact(world.owner, assessment, PART, "vault", true));
    for (String component : List.of("vault", "printer")) {
      String review =
          created(
                  AssessmentWorld.scope(
                      world.manager, assessment, component, "out", "It is on a separate network"))
              .path("reviewId")
              .asString();
      assertThat(factsState(review)).isEqualTo("vault".equals(component) ? "speak_against_it" : "");
    }
  }

  @Test
  void theAiLeavesRoomForComponentsOfPeople() {
    String message =
        said(
            world.owner,
            "Stores data: "
                + java.util.stream.IntStream.range(0, 30)
                    .mapToObj(i -> "part-" + i)
                    .collect(java.util.stream.Collectors.joining(", ")));
    StartedRun run = start("discovery");
    int refused = 0;
    for (int i = 0; i < 30; i++) {
      Map<String, Object> part = read(PART, true, message, "Stores data: part-0");
      part.put("component", "part-" + i);
      if (call(run, "save_customer_facts", part).statusCode() == 409) {
        refused++;
      }
    }
    assertThat(refused).isEqualTo(5);
    created(fact(world.owner, assessment, PART, "one of mine", true));
  }

  @Test
  void factsWaitForDecisionsThatRestOnThem() throws Exception {
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessment);
    try (Connection decision = Fixtures.superuser()) {
      decision.setAutoCommit(false);
      try (var lock =
          decision.prepareStatement(
              "SELECT 1 FROM psc.assessment_version WHERE id = ?::uuid FOR SHARE")) {
        lock.setString(1, version);
        lock.execute();
      }
      var change =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () -> fact(world.owner, assessment, STORES, null, true));
      assertThatThrownBy(() -> change.get(1, java.util.concurrent.TimeUnit.SECONDS))
          .isInstanceOf(java.util.concurrent.TimeoutException.class);
      decision.rollback();
      created(change.get(20, java.util.concurrent.TimeUnit.SECONDS));
    }
  }

  @Test
  void theSameAnswerAgainIsNotStoredTwice() {
    created(fact(world.owner, assessment, STORES, null, true));
    created(fact(world.owner, assessment, STORES, null, true));
    created(fact(world.manager, assessment, STORES, null, true));
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.customer_fact f JOIN psc.assessment_version v"
                    + " ON v.id = f.version_id WHERE v.assessment_id = ?::uuid",
                assessment))
        .isEqualTo(2);
  }

  private String reviewOf(HttpResponse<String> proposed) {
    assertThat(proposed.statusCode()).as(proposed.body()).isEqualTo(200);
    return Json.read(proposed.body()).path("data").path("reviewId").asString();
  }

  private String openReview(String kind) {
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid AND kind = ?"
            + " AND status = 'open'",
        assessment,
        kind);
  }

  private String factsState(String review) {
    JsonNode shown = ok(world.assessor2.browser().get("/api/v1/reviews/" + review));
    return shown
        .path("details")
        .valueStream()
        .filter(d -> "facts_state".equals(d.path("name").asString()))
        .map(d -> d.path("value").asString())
        .findFirst()
        .orElse("");
  }

  private HttpResponse<String> applicability(StartedRun run, String requirement, String status) {
    return call(
        run,
        "propose_applicability",
        map(
            "requirementId",
            requirement,
            "status",
            status,
            "justification",
            "The confirmed answers about the environment lead to this result of the rule.",
            "citations",
            List.of(map("kind", "catalogue", "ref", requirement))));
  }

  private HttpResponse<String> scope(StartedRun run, String component, String decision) {
    return call(
        run,
        "propose_scope_decision",
        map(
            "componentRef",
            component,
            "decision",
            decision,
            "justification",
            "The confirmed answers about the component lead to this result of the rule.",
            "citations",
            List.of(map("kind", "catalogue", "ref", "SDS-1.1"))));
  }

  // ---------- The database's own rules ----------

  @Test
  void theDatabaseKeepsLabelsSourcesAndHistory() {
    String message = said(world.owner, "We store demo data");
    StartedRun run = start("discovery");
    data(run, "save_customer_facts", read(STORES, true, message, "We store demo data"));
    String copy =
        "INSERT INTO psc.customer_fact (id, tenant_id, version_id, fact, value, label, recorded_by,"
            + " run_id, message_id, quote) SELECT gen_random_uuid(), tenant_id, version_id, fact,"
            + " value, %s, recorded_by, run_id, %s, quote FROM psc.customer_fact"
            + " WHERE run_id = ?";
    assertThatThrownBy(() ->
            Fixtures.exec(copy.formatted("'customer_declaration'", "message_id"), run.runId()))
        .hasMessageContaining("check constraint");
    assertThatThrownBy(() -> Fixtures.exec(copy.formatted("label", "NULL"), run.runId()))
        .hasMessageContaining("check constraint");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.customer_fact (id, tenant_id, version_id, fact, value, label,"
                    + " recorded_by) SELECT gen_random_uuid(), tenant_id, version_id, fact, value,"
                    + " 'customer_declaration', ? FROM psc.customer_fact WHERE run_id = ?",
                world.owner.userId(),
                run.runId()))
        .hasMessageContaining("actor_mismatch");
    for (String table : List.of("customer_fact", "chat_message")) {
      assertThatThrownBy(() -> Fixtures.exec("UPDATE psc." + table + " SET created_at = now()"))
          .isInstanceOf(RuntimeException.class);
      assertThatThrownBy(() -> Fixtures.exec("DELETE FROM psc." + table))
          .isInstanceOf(RuntimeException.class);
    }
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    assertThatThrownBy(() -> Fixtures.exec(copy.formatted("label", "message_id"), run.runId()))
        .hasMessageContaining("ai_record_run");
    AssessmentWorld.move(world.manager, assessment, "cancelled");
    HttpResponse<String> closed = say(world.owner, "Too late");
    assertThat(closed.statusCode()).as(closed.body()).isEqualTo(409);
    assertThat(code(closed)).isEqualTo("VERSION_IMMUTABLE");
    assertThat(fact(world.owner, assessment, STORES, null, true).statusCode()).isEqualTo(409);
  }

  // ---------- The customer's systems (FR-ARCH-02, FR-ARCH-04) ----------

  private static Map<String, Object> systems(List<?> components, List<?> connections) {
    return map(
        "components",
        components,
        "relationships",
        connections,
        "dataFlows",
        List.of(),
        "trustBoundaries",
        List.of());
  }

  private static Map<String, Object> component(String name, Map<String, Object> source) {
    return map("type", "database", "name", name, "source", source);
  }

  private static Map<String, Object> quoted(String ref, String quote) {
    return map("kind", "chat_message", "ref", ref, "quote", quote);
  }

  private JsonNode versions() {
    return ok(
        world
            .manager
            .browser()
            .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"));
  }

  private void decide(String id, String body) {
    ok(world.decideArchitecture(world.owner, id, body));
  }

  private String proposed(StartedRun run, Object body) {
    return data(run, "propose_architecture_version", body)
        .path("architectureVersionId")
        .asString(null);
  }

  @Test
  void whatTheAiReadsAboutSystemsCountsOnlyAfterAPersonConfirmedIt() {
    String said =
        said(
            world.owner,
            "The database is called ledger. payment-api communicates with ledger, not ledger and vault");
    StartedRun run = start("discovery");
    Map<String, Object> ledger = component("ledger", quoted(said, "The database is called ledger"));
    Map<String, Object> link =
        map(
            "from",
            "Payment-API",
            "to",
            "ledger",
            "type",
            "communicates_with",
            "source",
            quoted(said, "payment-api communicates with ledger"));
    Map<String, Object> nobody =
        map(
            "from",
            "ledger",
            "to",
            "vault",
            "type",
            "depends_on",
            "source",
            quoted(said, "ledger and vault"));
    Map<String, Object> unnamed = new java.util.LinkedHashMap<>(nobody);
    unnamed.put("source", quoted(said, "The database is called ledger"));
    int before = versions().size();
    Map<String, Object> versioned = new java.util.LinkedHashMap<>(ledger);
    versioned.put("componentVersion", "9.9");
    for (Map<String, Object> wrong :
        List.of(
            systems(List.of(ledger), List.of(unnamed)),
            systems(List.of(versioned), List.of()),
            more(List.of(flow(said, "The database is called ledger")), List.of()),
            more(List.of(), List.of(zone(said, "The database is called ledger"))))) {
      HttpResponse<String> refused = call(run, "propose_architecture_version", wrong);
      assertThat(code(refused)).isEqualTo("GUARDRAIL_REJECTED");
      assertThat(refused.body()).contains("NAME_NOT_FOUND");
    }
    String id = proposed(run, systems(List.of(ledger), List.of(link, nobody)));
    assertThat(id).isNotNull();
    JsonNode newest = versions().get(0);
    OpenApiSchemas.assertValid("ArchitectureVersionSummary", newest);
    assertThat(newest.path("proposedByAi").asBoolean()).isTrue();
    assertThat(newest.path("confirmed").asBoolean()).isFalse();
    assertThat(newest.path("proposal").path("agentRunId").asString())
        .isEqualTo(run.runId().toString());
    assertThat(newest.path("proposal").path("assessmentId").asString()).isEqualTo(assessment);
    JsonNode model = ok(world.manager.browser().get("/api/v1/architecture-versions/" + id));
    OpenApiSchemas.assertValidResponse("getArchitectureVersion", "200", model);
    assertThat(model.path("relationships")).hasSize(1); // the vault is no component
    JsonNode fact = model.path("elements").get(0).path("facts").get(0); // by name
    assertThat(fact.path("label").asString()).isEqualTo("ai_inference");
    assertThat(fact.path("sources").get(0).path("ref").asString())
        .isEqualTo(run.runId().toString());
    assertThat(fact.path("sources").get(1).path("ref").asString()).isEqualTo(said);
    assertThat(model.path("elements").get(1).path("facts").get(0).path("label").asString())
        .isEqualTo("customer_declaration");

    // One proposal at a time, and never again what a person rejected.
    Map<String, Object> zone =
        component("ledger two", quoted(said, "The database is called ledger"));
    assertThat(proposed(run, systems(List.of(ledger), List.of()))).isNull();
    assertThat(call(run, "propose_architecture_version", systems(List.of(zone), List.of())).body())
        .contains("NAME_NOT_FOUND");
    decide(id, "{\"decision\":\"reject\",\"corrections\":\"There is no ledger\"}");
    assertThat(proposed(run, systems(List.of(ledger), List.of(link)))).isNull();
    assertThat(versions()).hasSize(before + 1);

    String second = said(world.owner, "The database is called orders");
    Map<String, Object> orders =
        component("orders", quoted(second, "The database is called orders"));
    String next = proposed(run, systems(List.of(orders, ledger), List.of()));
    JsonNode after = ok(world.manager.browser().get("/api/v1/architecture-versions/" + next));
    assertThat(after.path("elements").valueStream().map(e -> e.path("name").asString()))
        .containsExactly("orders", AssessmentWorld.COMPONENT); // without the rejected one

    // A person takes it out without rejecting: that is an answer, too.
    world.architecture(true, AssessmentWorld.COMPONENT);
    assertThat(proposed(run, systems(List.of(orders), List.of()))).isNull();
  }

  private static Map<String, Object> more(List<?> flows, List<?> boundaries) {
    return map(
        "components",
        List.of(),
        "relationships",
        List.of(),
        "dataFlows",
        flows,
        "trustBoundaries",
        boundaries);
  }

  private static Map<String, Object> flow(String ref, String quote) {
    return map(
        "kind",
        "sensitive",
        "dataTypes",
        List.of("token", "personal_data"),
        "path",
        List.of("ledger", AssessmentWorld.COMPONENT),
        "source",
        quoted(ref, quote));
  }

  private static Map<String, Object> zone(String ref, String quote) {
    return map(
        "name",
        "core zone",
        "members",
        List.of("ledger", AssessmentWorld.COMPONENT),
        "source",
        quoted(ref, quote));
  }

  /** As the editor sends a stored version, with one more component. */
  private HttpResponse<String> saves(String basedOn, JsonNode stored, Map<String, Object> added) {
    Map<String, Object> body = new java.util.LinkedHashMap<>();
    body.put("basedOn", basedOn);
    for (String part : List.of("elements", "relationships", "dataFlows", "trustBoundaries")) {
      List<Object> parts = new java.util.ArrayList<>();
      for (JsonNode p : stored.path(part)) {
        tools.jackson.databind.node.ObjectNode plain =
            (tools.jackson.databind.node.ObjectNode) p.deepCopy();
        plain.remove("facts");
        parts.add(plain);
      }
      if ("elements".equals(part)) {
        parts.add(added);
      }
      body.put(part, parts);
    }
    return world
        .owner
        .browser()
        .post(
            "/api/v1/environments/" + world.environmentId + "/architecture-versions",
            Passkey.json().writeValueAsString(body));
  }

  private JsonNode stored(String id) {
    return ok(world.manager.browser().get("/api/v1/architecture-versions/" + id));
  }

  private static String labelOf(JsonNode parts, int index) {
    return parts.get(index).path("facts").get(0).path("label").asString();
  }

  @Test
  void whoSaysItStaysRightWhenPeopleAndTheAiTakeTurns() {
    String standing = standing();
    String words =
        "The database is called ledger. Tokens go from ledger to payment-api. The core zone holds"
            + " payment-api and ledger.";
    String said = said(world.owner, words);
    StartedRun run = start("discovery");
    Map<String, Object> ledger = component("ledger", quoted(said, "The database is called ledger"));
    Map<String, Object> all =
        more(
            List.of(flow(said, "Tokens go from ledger to payment-api")),
            List.of(zone(said, "The core zone holds payment-api and ledger")));
    // One name that cannot be stored does not take the others with it.
    all.put(
        "components",
        List.of(ledger, component("is called ledger.", quoted(said, "is called ledger."))));
    String rejected = proposed(run, all);
    decide(rejected, "{\"decision\":\"reject\",\"corrections\":\"Too early\"}");

    // The same component from a person, with the id the AI had given it, is the person's word.
    Map<String, Object> own = map("elementId", "c-2", "type", "database", "name", "ledger");
    JsonNode mine = created(saves(rejected, stored(standing), own));
    String saved = mine.path("architectureVersionId").asString();
    assertThat(labelOf(stored(saved).path("elements"), 0)).isEqualTo("customer_declaration");
    decide(saved, "{\"decision\":\"confirm\"}");

    // The flow and the zone were rejected; another way is new, and stays the AI's reading after
    // somebody changed something else.
    String later =
        said(
            world.owner,
            "Tokens go from payment-api to ledger. The outer zone holds ledger and"
                + " payment-api.");
    Map<String, Object> back = flow(later, "Tokens go from payment-api to ledger");
    back.put("path", List.of(AssessmentWorld.COMPONENT, "ledger"));
    Map<String, Object> outer = zone(later, "The outer zone holds ledger and payment-api");
    outer.put("name", "outer zone");
    String next = proposed(run, more(List.of(back), List.of(outer)));
    decide(next, "{\"decision\":\"confirm\"}");
    Map<String, Object> wiki = map("elementId", "c-9", "type", "service", "name", "wiki");
    String after =
        created(saves(next, stored(next), wiki)).path("architectureVersionId").asString();
    assertThat(labelOf(stored(after).path("dataFlows"), 0)).isEqualTo("ai_inference");
    assertThat(labelOf(stored(after).path("trustBoundaries"), 0)).isEqualTo("ai_inference");
    JsonNode changes =
        ok(
            world
                .manager
                .browser()
                .get("/api/v1/architecture-versions/" + after + "/diff?against=" + next));
    assertThat(changes.path("changes")).hasSize(1);
  }

  @Test
  void systemsNeedTheWordsOfAPersonInThisAssessment() {
    String said = said(world.owner, "The database is called archive");
    String mine = assessment;
    assessment = world.createAssessment(world.manager);
    String elsewhere = said(world.owner, "The database is called archive");
    assessment = mine;
    StartedRun run = start("discovery");
    int before = versions().size();
    for (Map<String, Object> source :
        List.of(
            quoted(said, "The database is named archive"),
            quoted(elsewhere, "The database is called archive"),
            quoted(UUID.randomUUID().toString(), "The database is called archive"))) {
      assertThat(
              call(
                      run,
                      "propose_architecture_version",
                      systems(List.of(component("archive", source)), List.of()))
                  .statusCode())
          .isIn(404, 422);
    }
    Map<String, Object> labelled =
        component("archive", quoted(said, "The database is called archive"));
    labelled.put("label", "verified_fact");
    assertThat(
            call(run, "propose_architecture_version", systems(List.of(labelled), List.of()))
                .statusCode())
        .isEqualTo(400);
    StartedRun other = start("validation_gaps");
    assertThat(
            call(
                    other,
                    "propose_architecture_version",
                    systems(
                        List.of(
                            component("archive", quoted(said, "The database is called archive"))),
                        List.of()))
                .statusCode())
        .isEqualTo(403);
    assertThat(versions()).hasSize(before);
  }

  @Test
  void theDatabaseHoldsTheAiToAddingWhatItRead() throws Exception {
    String said = said(world.owner, "The database is called cellar");
    StartedRun run = start("discovery");
    String previous = versions().get(0).path("architectureVersionId").asString();
    int next = versions().get(0).path("versionNo").asInt() + 1;
    String good = inferred(run.runId().toString(), said);
    for (String[] wrong :
        new String[][] {
          {
            "c-77",
            inferred(run.runId().toString(), UUID.randomUUID().toString()),
            "psc:architecture_source"
          },
          {"c-77", inferred(UUID.randomUUID().toString(), said), "psc:architecture_source"},
          {"c-77", good.replace("ai_inference\",", "verified_fact\","), "psc:architecture_source"},
          {"c-1", good, "psc:architecture_source"}, // would change what is there
        }) {
      assertThatThrownBy(() -> addAsAi(run.runId().toString(), previous, next, wrong[0], wrong[1]))
          .hasStackTraceContaining(wrong[2]);
    }
    addAsAi(run.runId().toString(), previous, next, "c-77", good);
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    assertThatThrownBy(() -> addAsAi(run.runId().toString(), previous, next, "c-77", good))
        .hasStackTraceContaining("psc:ai_record_run");
  }

  private static String inferred(String run, String message) {
    return "[{\"key\":\"recorded\",\"value\":true,\"label\":\"ai_inference\",\"sources\":["
        + "{\"kind\":\"ai_inference_run\",\"ref\":\""
        + run
        + "\"},{\"kind\":\"chat_message\",\"ref\":\""
        + message
        + "\"}]}]";
  }

  /** Writes a version as the program's role without a user, and takes it back. */
  private void addAsAi(String run, String previous, int versionNo, String part, String facts)
      throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (PreparedStatement p =
          c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
        p.setString(1, world.tenant.id().toString());
        p.execute();
      }
      UUID id = UUID.randomUUID();
      try (PreparedStatement p =
          c.prepareStatement(
              "INSERT INTO psc.architecture_version (id, tenant_id, environment_id, version_no,"
                  + " previous_id, run_id) VALUES (?, ?, ?, ?, ?::uuid, ?::uuid)")) {
        p.setObject(1, id);
        p.setObject(2, world.tenant.id());
        p.setObject(3, UUID.fromString(world.environmentId));
        p.setInt(4, versionNo);
        p.setString(5, previous);
        p.setString(6, run);
        p.execute();
      }
      try (PreparedStatement p =
          c.prepareStatement(
              "INSERT INTO psc.architecture_component (tenant_id, architecture_id, element_id, type,"
                  + " name, facts) VALUES (?, ?, ?, 'database', 'cellar', ?::jsonb)")) {
        p.setObject(1, world.tenant.id());
        p.setObject(2, id);
        p.setString(3, part);
        p.setString(4, facts);
        p.execute();
      }
      c.rollback();
    }
  }
}
