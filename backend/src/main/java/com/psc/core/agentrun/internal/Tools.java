package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.agentrun.internal.persistence.AiRecordStore.NewSuggestion;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.architecture.ArchitectureProposals;
import com.psc.core.architecture.Architectures;
import com.psc.core.assessment.AssessmentFacts;
import com.psc.core.assessment.ScopeProposals;
import com.psc.core.discovery.Discovery;
import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.evidence.PlannedEvidence;
import com.psc.core.evidence.PlannedEvidence.Planned;
import com.psc.core.identityaccess.OboCall;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.reporting.ReportDrafts;
import com.psc.core.retrieval.Retrieval;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.text.Quotes;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testing.RequiredTests;
import com.psc.core.transition.AiProposals;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Phase 1 tools (INTERNAL_TOOL_CONTRACTS.md, availability "implemented"). Every tool runs in
 * the token's tenant (RLS), on the run's own assessment version, and checks every id the model
 * supplies against it: ids of other tenants, assessments, products or packs are not found. Tools
 * only read or propose: statuses through the transition service with source {@code ai}, scope
 * decisions through the assessment module, escalations as review tasks, answers and measures as
 * suggestions a person takes over or not. Every passage quoted from evidence is looked up in it
 * here, whatever the AI service checked before. The caller (the dispatcher) holds the run row lock
 * and a transaction.
 */
@Component
class Tools {

  /** Trust labels of the result envelope. */
  static final String PLATFORM = "platform";

  static final String UNTRUSTED = "untrusted_tenant_content";

  /**
   * A tool's result: envelope trust, data, the id it concerned (for lineage), and extra audit
   * details (identifiers and counts only).
   */
  record Result(String trust, Object data, String subjectRef, Map<String, String> audit) {

    Result {
      audit = Map.copyOf(audit);
    }

    Result(String trust, Object data, String subjectRef) {
      this(trust, data, subjectRef, Map.of());
    }
  }

  /** Control characters a passage of cleaned text has no use for. */
  private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}&&[^\\n\\r\\t]]");

  /** What a tool runs with. */
  record Call(Run run, OboCall token, VersionContext version, JsonNode input) {}

  /** What no document replaces: a procedure of only these kinds is not met by what the AI reads. */
  private static final Set<String> BY_A_PERSON = Set.of("interview", "observation");

  private static final int DEFAULT_PAGE = 50;

  /** A page of text that would not fit the response limit is refused, never cut. */
  private static final int MAX_TEXT_BYTES = 60 * 1024;

  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final RequirementStatuses statuses;
  private static final String ESCALATED = "assessor_review_required";

  private final AiProposals proposals;
  private final EvidenceFacts evidence;
  private final EvidenceRecords records;
  private final Retrieval retrieval;
  private final RulePreviews rules;
  private final ScopeProposals scopes;
  private final ReviewTasks reviews;
  private final Discovery discovery;
  private final ArchitectureProposals architectures;
  private final AssessmentFacts assessments;
  private final Architectures confirmed;
  private final PlannedEvidence planned;
  private final RequiredTests tests;
  private final ReportDrafts drafts;
  private final AgentRunStore store;
  private final RunBatchStore batches;
  private final AiRecordStore suggestions;
  private final TextChecks text;
  private final JsonMapper json;

  Tools(
      VersionLookup versions,
      PackCatalogue catalogue,
      RequirementStatuses statuses,
      AiProposals proposals,
      EvidenceFacts evidence,
      EvidenceRecords records,
      Retrieval retrieval,
      RulePreviews rules,
      ScopeProposals scopes,
      ReviewTasks reviews,
      Discovery discovery,
      ArchitectureProposals architectures,
      AssessmentFacts assessments,
      Architectures confirmed,
      PlannedEvidence planned,
      RequiredTests tests,
      ReportDrafts drafts,
      AgentRunStore store,
      RunBatchStore batches,
      AiRecordStore suggestions,
      TextChecks text,
      JsonMapper json) {
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.proposals = proposals;
    this.evidence = evidence;
    this.records = records;
    this.retrieval = retrieval;
    this.rules = rules;
    this.scopes = scopes;
    this.reviews = reviews;
    this.discovery = discovery;
    this.architectures = architectures;
    this.assessments = assessments;
    this.confirmed = confirmed;
    this.planned = planned;
    this.tests = tests;
    this.drafts = drafts;
    this.store = store;
    this.batches = batches;
    this.suggestions = suggestions;
    this.text = text;
    this.json = json;
  }

  Result execute(String tool, Call call) {
    return switch (tool) {
      case "get_requirement" -> getRequirement(call);
      case "get_applicable_requirements" -> applicableRequirements(call);
      case "get_evidence" -> getEvidence(call);
      case "search_customer_documents" -> searchDocuments(call);
      case "search_authoritative_knowledge" -> searchKnowledge(call);
      case "validate_compliance_rule" -> validateRule(call);
      case "propose_applicability" -> proposeApplicability(call);
      case "save_draft_finding" -> saveDraftFinding(call);
      case "save_answer_suggestion" -> suggestAnswers(call);
      case "propose_remediation" -> suggestMeasure(call);
      case "propose_scope_decision" -> proposeScope(call);
      case "propose_verification_result" -> proposeVerification(call);
      case "request_human_review" -> requestReview(call);
      case "get_chat_messages" -> chatMessages(call);
      case "get_customer_facts" -> customerFacts(call);
      case "save_customer_facts" -> saveFact(call);
      case "propose_architecture_version" -> proposeArchitecture(call);
      case "ask_clarification" -> ask(call);
      case "get_planning_basis" -> planningBasis(call);
      case "get_report_basis" -> {
        requireCurrentVersion(call);
        yield new Result(PLATFORM, drafts.basis(call.version()), null);
      }
      case "submit_report_narrative" -> reportText(call);
      case "propose_evidence_requirements" -> remarkOnEvidence(call);
      case "create_security_test_plan" -> remarkOnTests(call);
      case "post_assistant_message" -> postMessage(call);
      case "complete_run" -> completeRun(call);
      default -> throw new IllegalStateException("not an implemented tool: " + tool);
    };
  }

  // ---------- Reads ----------

  private Result getRequirement(Call c) {
    PackCatalogue.PackVersion pack = pinnedPack(c);
    requirePack(pack, c.input().path("packId").asString());
    String requirementId = c.input().path("requirementId").asString();
    PackCatalogue.Requirement r =
        catalogue.requirement(pack.versionId(), requirementId).orElseThrow(ApiException::notFound);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("packId", pack.packId());
    data.put("packVersion", pack.packVersion());
    data.put("requirementId", r.requirementId());
    data.put("parentId", r.parentId());
    data.put("level", r.level());
    data.put("shortTitle", r.shortTitle());
    data.put("critical", r.critical());
    data.put("assessable", r.assessable());
    data.put(
        "testingProcedures",
        r.procedures().stream()
            .map(p -> Map.of("procedureId", p.procedureId(), "procedureTypes", p.procedureTypes()))
            .toList());
    // The standard's own words, only where the pack's licence allows it.
    data.put("text", catalogue.permittedText(pack.versionId(), requirementId).orElse(null));
    data.put(
        "evidenceDefinitions",
        catalogue.evidenceDefinitions(pack.versionId()).stream()
            .filter(d -> d.requirementIds().contains(requirementId))
            .map(d ->
                Map.of(
                    "definitionId",
                    d.definitionId(),
                    "title",
                    d.title(),
                    "validityDays",
                    d.validityDays(),
                    "questions",
                    d.questions().stream()
                        .map(q -> Map.of("fact", q.fact(), "type", q.type(), "text", q.text()))
                        .toList()))
            .toList());
    return new Result(PLATFORM, data, r.requirementId());
  }

  private Result applicableRequirements(Call c) {
    PackCatalogue.PackVersion pack = pinnedPack(c);
    JsonNode input = c.input();
    if (input.has("packId")) {
      requirePack(pack, input.path("packId").asString());
    }
    String status = input.has("status") ? input.path("status").asString() : null;
    int limit = input.path("page").path("limit").asInt(DEFAULT_PAGE);
    int offset = 0;
    if (input.path("page").has("cursor")) {
      offset = cursor(input.path("page").path("cursor").asString());
    }
    Map<String, RequirementStatuses.Conclusion> conclusions =
        statuses.conclusions(c.version().versionId());
    List<Map<String, Object>> all = new ArrayList<>();
    for (Map<String, Object> row :
        statuses.export(c.version().versionId(), c.version().versionNo())) {
      if (status == null || status.equals(row.get("applicability"))) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("requirementId", row.get("requirementId"));
        item.put("packId", row.get("packId"));
        item.put("critical", row.get("critical"));
        item.put("applicability", row.get("applicability"));
        item.put("evidenceValidation", row.get("evidenceValidation"));
        item.put("finding", row.get("finding"));
        item.put("proposedFinding", awaiting(row, conclusions));
        item.put("approval", row.get("approval"));
        all.add(item);
      }
    }
    int from = Math.min(offset, all.size());
    int to = Math.min(from + limit, all.size());
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("items", all.subList(from, to));
    data.put(
        "nextCursor",
        to < all.size()
            ? Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("o:" + to).getBytes(StandardCharsets.US_ASCII))
            : null);
    return new Result(PLATFORM, data, null);
  }

  /** The conclusion that waits for an assessor, or null: what a second opinion is about. */
  private static String awaiting(
      Map<String, Object> row, Map<String, RequirementStatuses.Conclusion> conclusions) {
    RequirementStatuses.Conclusion latest =
        conclusions.get(String.valueOf(row.get("requirementId")));
    return ESCALATED.equals(row.get("finding"))
            && latest != null
            && ESCALATED.equals(latest.resultingValue())
            && !ESCALATED.equals(latest.proposedValue())
        ? latest.proposedValue()
        : null;
  }

  /** The finding of a requirement as a second opinion sees it. */
  private String findingInQuestion(Call c, String requirementId) {
    Map<String, Object> row =
        statuses.export(c.version().versionId(), c.version().versionNo()).stream()
            .filter(r -> requirementId.equals(r.get("requirementId")))
            .findFirst()
            .orElseThrow(ApiException::notFound);
    String awaiting = awaiting(row, statuses.conclusions(c.version().versionId()));
    return awaiting != null ? awaiting : String.valueOf(row.get("finding"));
  }

  private Result getEvidence(Call c) {
    UUID evidenceId = UUID.fromString(c.input().path("evidenceId").asString());
    ObjectNode record =
        records.currentOf(evidenceId, c.run().assessmentId()).orElseThrow(ApiException::notFound);
    int versionNo = record.path("evidenceVersion").asInt();
    if (c.input().has("version") && c.input().path("version").asInt() != versionNo) {
      throw ApiException.notFound();
    }
    ObjectNode provenance = record.deepCopy();
    for (String core : List.of("schemaVersion", "evidenceId", "evidenceVersion", "createdAt")) {
      provenance.remove(core);
    }
    provenance.remove("mappings");
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("evidenceId", evidenceId.toString());
    data.put("evidenceVersion", versionNo);
    data.put("createdAt", record.path("createdAt").asString());
    data.put("provenance", provenance);
    data.put("mappings", record.path("mappings"));
    List<Map<String, Object>> excerpts = List.of();
    Map<String, String> read = Map.of("evidenceVersion", String.valueOf(versionNo));
    if (c.input().has("page")) {
      int page = c.input().path("page").asInt();
      EvidenceRecords.TextPage content = records.text(evidenceId, c.run().assessmentId(), page);
      if (json.writeValueAsString(content.text()).getBytes(StandardCharsets.UTF_8).length
          > MAX_TEXT_BYTES) {
        throw ApiException.conflict("CONFLICT", "The page is too large to be read by a run");
      }
      excerpts = List.of(Map.of("page", page, "pages", content.pages(), "text", content.text()));
      read = Map.of("evidenceVersion", String.valueOf(versionNo), "page", String.valueOf(page));
    }
    data.put(
        "content",
        Map.of("ref", "evidence:" + evidenceId + ":v" + versionNo, "excerpts", excerpts));
    return new Result(UNTRUSTED, data, evidenceId.toString(), read);
  }

  private static final int DEFAULT_FOUND = 8;

  /** Passages of this assessment only; the audit entry says how many, never what was asked. */
  private Result searchDocuments(Call c) {
    Set<String> requirements = new HashSet<>();
    c.input().path("requirementIds").forEach(r -> requirements.add(r.asString()));
    List<Map<String, Object>> chunks =
        retrieval
            .passages(
                c.run().assessmentId(),
                c.version().versionId(),
                requirements,
                query(c),
                c.input().path("k").asInt(DEFAULT_FOUND))
            .stream()
            .filter(p -> !records.staysHere(p.evidenceId()))
            .map(p ->
                Map.<String, Object>of(
                    "evidenceId", p.evidenceId().toString(),
                    "evidenceVersionId", p.evidenceVersionId().toString(),
                    "evidenceVersion", p.evidenceVersion(),
                    "page", p.page(),
                    "text", p.text()))
            .toList();
    return found(UNTRUSTED, chunks);
  }

  private Result searchKnowledge(Call c) {
    PackCatalogue.PackVersion pack = pinnedPack(c);
    if (c.input().has("packId")) {
      requirePack(pack, c.input().path("packId").asString());
    }
    List<Map<String, Object>> chunks =
        retrieval
            .guidance(
                pack.versionId(),
                c.input().path("requirementId").asString(null),
                query(c),
                c.input().path("k").asInt(DEFAULT_FOUND))
            .stream()
            .map(g ->
                Map.<String, Object>of(
                    "ref", g.ref(),
                    "documentTitle", g.documentTitle(),
                    "documentVersion", g.documentVersion(),
                    "heading", g.heading(),
                    "text", g.text()))
            .toList();
    return found(PLATFORM, chunks);
  }

  private static String query(Call c) {
    return c.input().path("query").asString().replace('\u0000', ' ');
  }

  /** The best ones that fit into an answer; a passage is never cut. */
  private Result found(String trust, List<Map<String, Object>> chunks) {
    List<Map<String, Object>> fitting = new ArrayList<>();
    int bytes = 0;
    for (Map<String, Object> chunk : chunks) {
      bytes += json.writeValueAsString(chunk).getBytes(StandardCharsets.UTF_8).length + 1;
      if (bytes > MAX_TEXT_BYTES) {
        break;
      }
      fitting.add(chunk);
    }
    return new Result(
        trust, Map.of("chunks", fitting), null, Map.of("found", String.valueOf(fitting.size())));
  }

  private Result validateRule(Call c) {
    String requirementId = trackedRequirement(c, c.input().path("requirementId").asString());
    Set<String> types = new HashSet<>();
    c.input().path("ruleTypes").forEach(t -> types.add(t.asString()));
    List<Map<String, Object>> results = new ArrayList<>();
    // Evaluated without recording: this tool is a read (security review 1.6a M3).
    for (RulePreviews.Preview rule : rules.preview(c.version(), requirementId, types)) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("ruleId", rule.ruleId());
      item.put("ruleVersion", rule.ruleVersion());
      item.put("ruleType", rule.ruleType());
      item.put("result", rule.result());
      if (rule.reason() != null) {
        item.put("rationale", rule.reason());
      }
      results.add(item);
    }
    return new Result(PLATFORM, Map.of("results", results), requirementId);
  }

  // ---------- Proposals ----------

  private Result proposeApplicability(Call c) {
    JsonNode in = c.input();
    text.require(in.path("justification").asString());
    String requirementId = trackedRequirement(c, in.path("requirementId").asString());
    Citations cited = citations(c, requirementId, in.path("citations"));
    if (!cited.guidance().isEmpty()) {
      throw citationKindNotAvailable(); // kept with a judgement only
    }
    AiProposals.Outcome outcome =
        proposals.propose(
            "proposeApplicability",
            c.version(),
            requirementId,
            Dimension.APPLICABILITY,
            in.path("status").asString(),
            in.path("justification").asString(),
            cited.evidence(),
            cited.catalogue(),
            c.run().initiatedBy());
    return new Result(PLATFORM, verdict(outcome), requirementId);
  }

  private Result saveDraftFinding(Call c) {
    JsonNode in = c.input();
    text.require(in.path("rationale").asString());
    String requirementId = trackedRequirement(c, in.path("requirementId").asString());
    String proposed = in.path("proposedStatus").asString();
    Citations cited = citations(c, requirementId, in.path("citations"));
    // A conclusion rests on the requirement's own evidence (review 1.5b M3): refused here, so a
    // Satisfied or Not Satisfied without it never reaches a status write.
    if (("satisfied".equals(proposed) || "not_satisfied".equals(proposed))
        && cited.evidence().isEmpty()) {
      throw TextChecks.rejected(
          "AI_CONCLUSION_WITHOUT_OWN_EVIDENCE",
          "A conclusion must cite evidence mapped to this requirement");
    }
    List<Map<String, Object>> read = read(c, requirementId, in.path("evidenceRead"));
    for (UUID evidenceId : cited.evidence()) {
      if (!wasRead(read, evidenceId)) {
        throw TextChecks.rejected(
            "CITATION_EVIDENCE_NOT_READ", "Cited evidence must be named in evidenceRead");
      }
    }
    List<Map<String, Object>> quotes = quotes(c, cited.evidence(), read, in.path("quotes"));
    if (("satisfied".equals(proposed) || "not_satisfied".equals(proposed)) && quotes.isEmpty()) {
      throw TextChecks.rejected(
          "AI_CONCLUSION_WITHOUT_QUOTE", "A conclusion must quote the evidence it rests on");
    }
    List<Map<String, Object>> procedures =
        procedures(c, requirementId, proposed, cited.evidence(), in.path("procedures"));
    AiProposals.Outcome outcome =
        proposals.propose(
            "saveDraftFinding",
            c.version(),
            requirementId,
            Dimension.FINDING,
            proposed,
            in.path("rationale").asString(),
            cited.evidence(),
            cited.catalogue(),
            c.run().initiatedBy());
    Map<String, Object> judgement = new LinkedHashMap<>();
    judgement.put("proposedStatus", proposed);
    judgement.put("rationale", in.path("rationale").asString());
    judgement.put("verdict", outcome.verdict());
    judgement.put("resultingValue", outcome.resultingValue());
    judgement.put("quotes", quotes);
    judgement.put("evidence", read);
    judgement.put("procedures", procedures);
    // Explains the requirement; it is not evidence and no status rests on it.
    judgement.put(
        "guidance",
        cited.guidance().stream()
            .map(g ->
                Map.of(
                    "ref", g.ref(),
                    "documentTitle", g.documentTitle(),
                    "documentVersion", g.documentVersion(),
                    "heading", g.heading()))
            .toList());
    keep(c, requirementId, "judgement", null, null, judgement);
    return new Result(PLATFORM, verdict(outcome), requirementId);
  }

  /**
   * The judgement of every testing procedure of the pinned catalogue, in its order: none left out,
   * named twice or invented, and a conclusion only if it follows from them (FR-COV-01, ADR-0025
   * amendment 9). Without a conclusion they may be missing; then each is kept as not judged.
   */
  private List<Map<String, Object>> procedures(
      Call c, String requirementId, String proposed, Collection<UUID> cited, JsonNode given) {
    boolean conclusion = "satisfied".equals(proposed) || "not_satisfied".equals(proposed);
    List<PackCatalogue.Procedure> expected =
        catalogue
            .requirement(c.version().packVersionId(), requirementId)
            .orElseThrow(ApiException::notFound)
            .procedures();
    if (given.isEmpty() && !conclusion) {
      // Accounted for, too: each is named as open.
      return expected.stream()
          .map(p ->
              Map.<String, Object>of(
                  "procedureId",
                  p.procedureId(),
                  "result",
                  "not_judged",
                  "evidenceIds",
                  List.of(),
                  "reason",
                  "The AI gave no answer that can be used for this procedure"))
          .toList();
    }
    Map<String, JsonNode> said = new LinkedHashMap<>();
    for (JsonNode p : given) {
      if (said.put(p.path("procedureId").asString(), p) != null) {
        throw incomplete();
      }
    }
    if (said.size() != expected.size()) {
      throw incomplete();
    }
    List<Map<String, Object>> judged = new ArrayList<>();
    Set<String> results = new java.util.HashSet<>();
    for (PackCatalogue.Procedure procedure : expected) {
      JsonNode p = said.get(procedure.procedureId());
      if (p == null) {
        throw incomplete();
      }
      text.require(p.path("reason").asString());
      List<String> evidenceIds = new ArrayList<>();
      for (JsonNode id : p.path("evidenceIds")) {
        if (!cited.contains(UUID.fromString(id.asString()))) {
          throw withoutEvidence();
        }
        evidenceIds.add(id.asString());
      }
      String result = p.path("result").asString();
      if (!"not_shown".equals(result) && evidenceIds.isEmpty()) {
        throw withoutEvidence();
      }
      if ("met".equals(result) && BY_A_PERSON.containsAll(procedure.procedureTypes())) {
        throw TextChecks.rejected(
            "PROCEDURE_NEEDS_A_PERSON", "An interview or observation is carried out by a person");
      }
      results.add(result);
      judged.add(
          Map.of(
              "procedureId",
              procedure.procedureId(),
              "result",
              result,
              "evidenceIds",
              evidenceIds,
              "reason",
              p.path("reason").asString()));
    }
    if ("satisfied".equals(proposed) && !results.equals(Set.of("met"))
        || "not_satisfied".equals(proposed) && !results.contains("not_met")) {
      throw TextChecks.rejected(
          "CONCLUSION_AGAINST_PROCEDURES", "The conclusion does not follow from the procedures");
    }
    return judged;
  }

  private static ApiException incomplete() {
    return TextChecks.rejected(
        "PROCEDURES_INCOMPLETE", "Every testing procedure of the requirement is judged once");
  }

  private static ApiException withoutEvidence() {
    return TextChecks.rejected(
        "PROCEDURE_WITHOUT_EVIDENCE", "A judged procedure rests on evidence the finding cites");
  }

  /** Answers a person may take over as their own; until then they count for nothing. */
  private Result suggestAnswers(Call c) {
    JsonNode in = c.input();
    String requirementId = trackedRequirement(c, in.path("requirementId").asString());
    requireCurrentVersion(c);
    UUID evidenceId = UUID.fromString(in.path("evidenceId").asString());
    Map<String, JsonNode> values = new LinkedHashMap<>();
    List<String> wanted = new ArrayList<>();
    for (JsonNode answer : in.path("answers")) {
      if (values.put(answer.path("fact").asString(), answer.path("value")) != null) {
        throw ApiException.badRequest("INVALID_INPUT", "A question is answered twice");
      }
      wanted.add(answer.path("quote").asString());
    }
    UUID evidenceVersionId =
        records.checkAnswers(
            evidenceId,
            in.path("evidenceVersion").asInt(),
            c.run().assessmentId(),
            requirementId,
            in.path("definitionId").asString(),
            values);
    JsonNode date = in.path("evidenceDate");
    if (date.isObject()) {
      requireDate(date.path("date").asString());
      wanted.add(date.path("quote").asString());
    }
    List<Integer> pages = located(c, evidenceId, wanted);
    List<Map<String, Object>> answers = new ArrayList<>();
    for (JsonNode answer : in.path("answers")) {
      answers.add(
          Map.of(
              "fact",
              answer.path("fact").asString(),
              "value",
              answer.path("value"),
              "quote",
              answer.path("quote").asString(),
              "page",
              pages.get(answers.size())));
    }
    Map<String, Object> content = new LinkedHashMap<>();
    content.put("answers", answers);
    content.put(
        "evidenceDate",
        date.isObject()
            ? Map.of(
                "date",
                date.path("date").asString(),
                "quote",
                date.path("quote").asString(),
                "page",
                pages.getLast())
            : null);
    UUID id =
        keep(
            c,
            requirementId,
            "answers",
            evidenceVersionId,
            in.path("definitionId").asString(),
            content);
    return new Result(PLATFORM, Map.of("suggestionId", id.toString()), requirementId);
  }

  /** A measure a person may create from; it has no owner, no date and no effect. */
  private Result suggestMeasure(Call c) {
    JsonNode in = c.input();
    text.require(in.path("recommendation").asString());
    text.require(in.path("securityImpact").asString());
    String requirementId = trackedRequirement(c, in.path("requirementId").asString());
    Map<String, Object> content = new LinkedHashMap<>();
    for (String field : List.of("recommendation", "securityImpact", "priority")) {
      content.put(field, in.path(field).asString());
    }
    UUID id = keep(c, requirementId, "measure", null, null, content);
    return new Result(PLATFORM, Map.of("suggestionId", id.toString()), requirementId);
  }

  private Result proposeScope(Call c) {
    JsonNode in = c.input();
    text.require(in.path("justification").asString());
    requireCurrentVersion(c);
    for (JsonNode citation : in.path("citations")) {
      String ref = citation.path("ref").asString();
      switch (citation.path("kind").asString()) {
        case "evidence" -> {
          if (records.currentOf(uuidOrReject(ref), c.run().assessmentId()).isEmpty()) {
            throw citationRejected();
          }
        }
        case "catalogue" -> {
          if (!catalogue.requirementExists(c.version().packVersionId(), ref)) {
            throw citationRejected();
          }
        }
        default -> throw citationKindNotAvailable();
      }
    }
    Map<String, Object> decision =
        scopes.propose(
            c.run().assessmentId(),
            in.path("componentRef").asString(),
            in.path("decision").asString(),
            in.path("justification").asString(),
            c.run().id(),
            citationList(in.path("citations")));
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("scopeDecisionId", decision.get("scopeDecisionId"));
    data.put("decision", decision.get("decision"));
    data.put("approvalState", decision.get("approvalState"));
    data.put("reviewId", decision.get("reviewId"));
    return new Result(PLATFORM, data, String.valueOf(decision.get("scopeDecisionId")));
  }

  private Result proposeVerification(Call c) {
    JsonNode in = c.input();
    String reasons = in.path("reasons").asString();
    text.require(reasons);
    // The subject is bound by Core when the run starts (SR-10), never chosen by the model.
    String requirementId = c.run().subjectRequirementId();
    if (requirementId == null) {
      throw ApiException.forbidden("FORBIDDEN", "Only a verification run records a result");
    }
    trackedRequirement(c, requirementId);
    String outcome = in.path("outcome").asString();
    Set<UUID> own = own(c, requirementId);
    List<Map<String, Object>> read = read(c, requirementId, in.path("evidenceRead"));
    List<Map<String, Object>> quotes = quotes(c, List.copyOf(own), read, in.path("quotes"));
    String finding = findingInQuestion(c, requirementId);
    if (in.has("finding") && !finding.equals(in.path("finding").asString())) {
      throw ApiException.conflict("FINDING_CHANGED", "The finding changed since it was read");
    }
    if (!"insufficient".equals(outcome)
        && (!in.has("finding") || (quotes.isEmpty() && !own.isEmpty()))) {
      throw TextChecks.rejected(
          "AI_OPINION_WITHOUT_BASIS", "An opinion must name its finding and quote the evidence");
    }
    UUID reviewId = null;
    if (!"agree".equals(outcome)) {
      reviewId = escalate(c, requirementId, "verification_" + outcome, reasons);
    }
    UUID id = UUID.randomUUID();
    store.insertVerification(
        id,
        c.version().versionId(),
        requirementId,
        c.run().id(),
        outcome,
        reasons,
        c.run().initiatedBy(),
        reviewId);
    keep(
        c,
        requirementId,
        "second_opinion",
        null,
        null,
        Map.of(
            "outcome",
            outcome,
            "finding",
            finding,
            "reasons",
            reasons,
            "quotes",
            quotes,
            "evidence",
            read));
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("verificationId", id.toString());
    data.put("outcome", outcome);
    data.put("reviewId", reviewId == null ? null : reviewId.toString());
    return new Result(PLATFORM, data, requirementId);
  }

  // ---------- Evidence and tests ----------

  private static final int MAX_COMPONENTS = 500;

  private Result planningBasis(Call c) {
    String requirementId = trackedRequirement(c, c.input().path("requirementId").asString());
    List<Planned> evidenceOf = planned.of(c.version().versionId(), requirementId);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put(
        "evidence",
        evidenceOf.stream()
            .map(e -> {
              Map<String, Object> item = new LinkedHashMap<>();
              item.put("definitionId", e.definitionId());
              item.put("evidenceType", e.evidenceType());
              item.put("targetComponentTypes", e.targetComponentTypes());
              item.put("methods", e.methods());
              item.put("state", e.state());
              return item;
            })
            .toList());
    data.put("tests", tests.of(c.version(), requirementId));
    data.put(
        "components",
        components(c).stream()
            .filter(x -> evidenceOf.stream().anyMatch(e -> fits(e, x)))
            .limit(MAX_COMPONENTS)
            .map(x -> Map.of("name", x.name(), "type", x.type()))
            .toList());
    // The names of components are the customer's words.
    return new Result(UNTRUSTED, data, requirementId);
  }

  private List<Architectures.Component> components(Call c) {
    return assessments
        .architecture(c.version().versionId())
        .map(confirmed::components)
        .orElse(List.of());
  }

  /** Evidence that names no kind of component can come from any. */
  private static boolean fits(Planned evidence, Architectures.Component component) {
    return evidence.targetComponentTypes().isEmpty()
        || evidence.targetComponentTypes().contains(component.type());
  }

  /** What the AI says about the planned evidence. The plan itself is changed by people only. */
  private Result remarkOnEvidence(Call c) {
    requireCurrentVersion(c);
    String requirementId = trackedRequirement(c, c.input().path("requirementId").asString());
    Map<String, Planned> plan = new LinkedHashMap<>();
    planned.of(c.version().versionId(), requirementId).forEach(p -> plan.put(p.definitionId(), p));
    List<Architectures.Component> known = components(c);
    List<Map<String, Object>> items = new ArrayList<>();
    Set<String> said = new HashSet<>();
    for (JsonNode item : c.input().path("items")) {
      String definitionId = item.path("definitionId").asString();
      Planned evidenceOf = plan.get(definitionId);
      if (evidenceOf == null || !said.add(definitionId)) {
        throw TextChecks.rejected(
            "EVIDENCE_NOT_PLANNED", "Only evidence of the plan, and each kind of it once");
      }
      List<String> names = new ArrayList<>();
      for (JsonNode name : item.path("components")) {
        names.add(
            known.stream()
                .filter(x -> x.name().equals(name.asString()) && fits(evidenceOf, x))
                .map(Architectures.Component::name)
                .findFirst()
                .orElseThrow(() ->
                    TextChecks.rejected(
                        "COMPONENT_UNKNOWN",
                        "Only components of the confirmed architecture that fit the evidence")));
      }
      text.require(item.path("reason").asString());
      items.add(
          Map.of(
              "definitionId",
              definitionId,
              "components",
              names,
              "reason",
              item.path("reason").asString()));
    }
    requireTogether(items);
    UUID id = keep(c, requirementId, "evidence_plan", null, null, Map.of("items", items));
    return new Result(PLATFORM, Map.of("suggestionId", id.toString()), requirementId);
  }

  /** As people see them, one after the other: nothing prohibited is spread over several texts. */
  private static void requireTogether(List<Map<String, Object>> items) {
    List<String> all = new ArrayList<>();
    for (Map<String, Object> item : items) {
      if (item.get("components") instanceof List<?> names) {
        names.forEach(n -> all.add(String.valueOf(n)));
      }
      all.add(String.valueOf(item.get("reason")));
    }
    if (DlpRuleset.packaged().prohibited(String.join(" ", all))
        || DlpRuleset.packaged().prohibited(String.join("", all))) {
      throw TextChecks.rejected(
          "TEXT_PROHIBITED_DATA", "The texts together contain data the DLP rules prohibit");
    }
  }

  /** Which tests the AI would plan. It makes no plan, names no target and starts nothing. */
  private Result remarkOnTests(Call c) {
    requireCurrentVersion(c);
    String requirementId = trackedRequirement(c, c.input().path("requirementId").asString());
    Map<String, RequiredTests.RequiredTest> known =
        tests.of(c.version(), requirementId).stream()
            .collect(Collectors.toMap(RequiredTests.RequiredTest::testId, Function.identity()));
    List<Map<String, Object>> chosen = new ArrayList<>();
    for (JsonNode test : c.input().path("tests")) {
      String testId = test.path("testId").asString();
      RequiredTests.RequiredTest asked = known.remove(testId);
      if (asked == null) {
        throw TextChecks.rejected(
            "TEST_UNKNOWN", "Only tests the pack has for the requirement, and each once");
      }
      text.require(test.path("reason").asString());
      // Whether the standard asks for it and it can be done is said by Core, never by the AI.
      chosen.add(
          Map.of(
              "testId", testId,
              "reason", test.path("reason").asString(),
              "needed", asked.needed(),
              "available", asked.available()));
    }
    requireTogether(chosen);
    UUID id = keep(c, requirementId, "test_plan", null, null, Map.of("tests", chosen));
    return new Result(PLATFORM, Map.of("suggestionId", id.toString()), requirementId);
  }

  /** A text for the draft of the report; its numbers are put in by the reporting module. */
  private Result reportText(Call c) {
    requireCurrentVersion(c);
    String written = c.input().path("text").asString();
    text.require(written);
    UUID id =
        drafts.keepText(
            c.version(),
            c.run().id(),
            c.input().path("results").asString(),
            c.input().path("sectionId").asString(),
            written);
    return new Result(PLATFORM, Map.of("textId", id.toString()), null);
  }

  // ---------- Chat and customer facts ----------

  private Result chatMessages(Call c) {
    requireCurrentVersion(c);
    Discovery.Messages chat = discovery.messages(c.version());
    List<Map<String, Object>> messages = new ArrayList<>();
    for (Discovery.Message m : chat.messages()) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("messageId", m.messageId().toString());
      item.put("role", m.role());
      item.put("text", m.text());
      item.put("fact", m.fact());
      item.put("component", m.component());
      messages.add(item);
    }
    return new Result(
        UNTRUSTED,
        Map.of("messages", messages, "more", chat.more()),
        null,
        Map.of("messages", String.valueOf(messages.size())));
  }

  private Result customerFacts(Call c) {
    requireCurrentVersion(c);
    Discovery.Overview known = discovery.overview(c.version());
    Set<String> decided = scopes.decided(c.version().versionId());
    Map<String, Object> data = new LinkedHashMap<>();
    data.put(
        "questions",
        known.questions().stream()
            .map(q -> Map.of("fact", q.fact(), "type", q.type(), "text", q.text()))
            .toList());
    data.put("componentsQuestion", known.componentsQuestion());
    data.put("environment", known.environment().stream().map(Tools::fact).toList());
    data.put(
        "components",
        known.components().stream()
            .map(k ->
                Map.of(
                    "component", k.name(),
                    "scopeResult", k.scopeResult(),
                    "decided", decided.contains(k.name()),
                    "facts", k.facts().stream().map(Tools::fact).toList()))
            .toList());
    // The names of components are the customer's words.
    return new Result(UNTRUSTED, data, null);
  }

  private static Map<String, Object> fact(Discovery.Fact f) {
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("fact", f.fact());
    item.put("state", f.state());
    item.put("value", f.value());
    return item;
  }

  /** What the AI read; the label is Core's, and it counts for nothing until a person confirms. */
  private Result saveFact(Call c) {
    JsonNode in = c.input();
    requireCurrentVersion(c);
    JsonNode source = in.path("source");
    UUID ref = UUID.fromString(source.path("ref").asString());
    String quote = source.path("quote").asString();
    UUID messageId = null;
    UUID evidenceVersionId = null;
    Integer page = null;
    if ("evidence".equals(source.path("kind").asString())) {
      page = located(c, ref, List.of(quote)).getFirst();
      evidenceVersionId = records.currentVersion(ref, c.run().assessmentId());
    } else {
      messageId = ref;
    }
    boolean saved =
        discovery.infer(
            c.version(),
            c.run().id(),
            new Discovery.Inference(
                in.path("fact").asString(),
                in.has("component") ? in.path("component").asString() : null,
                in.path("value").isNull() ? null : in.path("value"),
                messageId,
                evidenceVersionId,
                page,
                quote));
    return new Result(PLATFORM, Map.of("saved", saved), in.path("fact").asString());
  }

  private Result proposeArchitecture(Call c) {
    requireCurrentVersion(c);
    JsonNode in = c.input();
    requireRead(c, in);
    UUID id =
        architectures.propose(
            c.run().id(),
            new ArchitectureProposals.Proposal(
                in.path("components")
                    .valueStream()
                    .map(p ->
                        new ArchitectureProposals.Component(
                            p.path("type").asString(),
                            named(p, p.path("name")),
                            p.has("componentVersion") ? named(p, p.path("componentVersion")) : null,
                            readIn(p)))
                    .toList(),
                in.path("relationships")
                    .valueStream()
                    .map(p ->
                        new ArchitectureProposals.Connection(
                            named(p, p.path("from")),
                            named(p, p.path("to")),
                            p.path("type").asString(),
                            readIn(p)))
                    .toList(),
                in.path("dataFlows")
                    .valueStream()
                    .map(p ->
                        new ArchitectureProposals.Flow(
                            p.path("kind").asString(),
                            texts(p.path("dataTypes")),
                            allNamed(p, p.path("path")),
                            readIn(p)))
                    .toList(),
                in.path("trustBoundaries")
                    .valueStream()
                    .map(p ->
                        new ArchitectureProposals.Boundary(
                            named(p, p.path("name")), allNamed(p, p.path("members")), readIn(p)))
                    .toList()));
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("architectureVersionId", id == null ? null : id.toString());
    return new Result(PLATFORM, data, id == null ? "nothing_new" : id.toString());
  }

  /** The quoted words of every part have to stand in its source; each source is read once. */
  private void requireRead(Call c, JsonNode proposal) {
    Map<UUID, List<String>> inMessages = new LinkedHashMap<>();
    Map<UUID, List<String>> inEvidence = new LinkedHashMap<>();
    proposal
        .valueStream()
        .flatMap(JsonNode::valueStream)
        .map(part -> part.path("source"))
        .forEach(source ->
            (isEvidence(source) ? inEvidence : inMessages)
                .computeIfAbsent(
                    UUID.fromString(source.path("ref").asString()), ref -> new ArrayList<>())
                .add(source.path("quote").asString()));
    inMessages.forEach((ref, quotes) -> discovery.requireWritten(c.version(), ref, quotes));
    inEvidence.forEach((ref, quotes) -> {
      if (records.staysHere(ref) || !records.maps(ref, c.version().versionId())) {
        throw ApiException.notFound();
      }
      located(c, ref, quotes);
    });
  }

  private static boolean isEvidence(JsonNode source) {
    return "evidence".equals(source.path("kind").asString());
  }

  private static ArchitectureProposals.ReadIn readIn(JsonNode part) {
    JsonNode source = part.path("source");
    return new ArchitectureProposals.ReadIn(
        isEvidence(source), UUID.fromString(source.path("ref").asString()));
  }

  /** Names and versions are only what the quoted words of the part say. */
  private static String named(JsonNode part, JsonNode wanted) {
    String name = wanted.asString();
    String quote = Quotes.oneLine(part.path("source").path("quote").asString());
    if (!Quotes.inWords(quote.toLowerCase(Locale.ROOT), name.toLowerCase(Locale.ROOT))) {
      throw TextChecks.rejected("NAME_NOT_FOUND", "The quoted words do not name it");
    }
    return name;
  }

  private static List<String> allNamed(JsonNode part, JsonNode wanted) {
    return wanted.valueStream().map(name -> named(part, name)).toList();
  }

  private static List<String> texts(JsonNode array) {
    return array.valueStream().map(JsonNode::asString).toList();
  }

  private Result ask(Call c) {
    requireCurrentVersion(c);
    UUID id =
        discovery.ask(
            c.version(),
            c.run().id(),
            c.input().path("fact").asString(),
            c.input().has("component") ? c.input().path("component").asString() : null);
    return new Result(PLATFORM, Map.of("questionId", id.toString()), id.toString());
  }

  private Result postMessage(Call c) {
    String message = c.input().path("text").asString();
    text.require(message);
    requireCurrentVersion(c);
    UUID id = discovery.post(c.version(), c.run().id(), message);
    return new Result(PLATFORM, Map.of("messageId", id.toString()), id.toString());
  }

  // ---------- Control ----------

  private Result requestReview(Call c) {
    String reason = c.input().path("reason").asString();
    text.require(reason);
    String requirementId = trackedRequirement(c, c.input().path("subjectRef").asString());
    UUID reviewId = escalate(c, requirementId, "request_human_review", reason);
    return new Result(PLATFORM, Map.of("reviewId", reviewId.toString()), requirementId);
  }

  private Result completeRun(Call c) {
    if (c.input().has("summary") && !c.input().path("summary").asString().isEmpty()) {
      // Checked like any AI text, then dropped: the summary is not an output sink (ADR-0029).
      text.require(c.input().path("summary").asString());
    }
    String outcome = c.input().path("outcome").asString();
    // Requirements the segment leaves without human review (INTERNAL_TOOL_CONTRACTS §5): only ids
    // enumerated on the run's pinned version are kept; anything else is counted and dropped, never
    // stored. The list replaces the run's previous one (the latest segment end wins).
    // One query for the version's requirement ids, not one per reported id (security review L2).
    Set<String> enumerated = new HashSet<>();
    for (Map<String, Object> row :
        statuses.export(c.version().versionId(), c.version().versionNo())) {
      enumerated.add(String.valueOf(row.get("requirementId")));
    }
    List<String> unreviewed = new ArrayList<>();
    int ignored = 0;
    for (JsonNode item : c.input().path("unreviewedRequirements")) {
      String id = item.asString();
      if (enumerated.contains(id)) {
        unreviewed.add(id);
      } else {
        ignored++;
      }
    }
    JsonNode stoppedBy = c.input().path("stoppedBy");
    if (stoppedBy.isString() && !"failed".equals(outcome)) {
      throw ApiException.badRequest("INVALID_INPUT", "stoppedBy belongs to a failed run");
    }
    if (!store.endSegment(
        c.run().id(), outcome, unreviewed, stoppedBy.isString() ? stoppedBy.asString() : null)) {
      throw ApiException.forbidden("FORBIDDEN", "The run is not active");
    }
    // Advisory only (SR-11): Core's own predicates decide lifecycle advancement.
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("runStatus", outcome);
    data.put("nextState", c.version().lifecycleState());
    return new Result(
        PLATFORM,
        data,
        null,
        Map.of(
            "unreviewedCount", String.valueOf(unreviewed.size()),
            "ignoredCount", String.valueOf(ignored)));
  }

  // ---------- Helpers ----------

  private UUID keep(
      Call c,
      String requirementId,
      String kind,
      UUID evidenceVersionId,
      String definitionId,
      Map<String, Object> content) {
    String text = json.writeValueAsString(content);
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
      throw TextChecks.rejected("TEXT_TOO_LONG", "The suggestion is too long");
    }
    return suggestions.insert(
        new NewSuggestion(
            c.version().versionId(),
            c.run().id(),
            requirementId,
            kind,
            evidenceVersionId,
            definitionId,
            text));
  }

  /** What the model was given: the requirement's own evidence in its current versions. */
  private List<Map<String, Object>> read(Call c, String requirementId, JsonNode entries) {
    Set<UUID> own = entries.isEmpty() ? Set.of() : own(c, requirementId);
    Map<UUID, Integer> versions = new LinkedHashMap<>();
    for (JsonNode entry : entries) {
      UUID evidenceId = uuidOrReject(entry.path("evidenceId").asString());
      int version = entry.path("evidenceVersion").asInt();
      int current =
          records
              .currentOf(evidenceId, c.run().assessmentId())
              .orElseThrow(ApiException::notFound)
              .path("evidenceVersion")
              .asInt();
      if (version != current || !own.contains(evidenceId)) {
        throw ApiException.conflict(
            "EVIDENCE_SUPERSEDED", "The evidence changed since the AI read it");
      }
      versions.put(evidenceId, version);
    }
    return versions.entrySet().stream()
        .map(e ->
            Map.<String, Object>of(
                "evidenceId", e.getKey().toString(), "evidenceVersion", e.getValue()))
        .toList();
  }

  private static boolean wasRead(List<Map<String, Object>> read, UUID evidenceId) {
    return read.stream().anyMatch(r -> evidenceId.toString().equals(r.get("evidenceId")));
  }

  /** Quotes with the page each stands on; only from {@code allowed} evidence that was read. */
  private List<Map<String, Object>> quotes(
      Call c, List<UUID> allowed, List<Map<String, Object>> read, JsonNode quotes) {
    Map<UUID, List<String>> byEvidence = new LinkedHashMap<>();
    for (JsonNode quote : quotes) {
      UUID evidenceId = uuidOrReject(quote.path("evidenceId").asString());
      if (!allowed.contains(evidenceId)) {
        throw TextChecks.rejected(
            "QUOTE_EVIDENCE_NOT_CITED", "A quote must come from cited evidence of the requirement");
      }
      if (!wasRead(read, evidenceId)) {
        throw TextChecks.rejected(
            "QUOTE_EVIDENCE_NOT_READ", "A quote must come from evidence named in evidenceRead");
      }
      byEvidence
          .computeIfAbsent(evidenceId, e -> new ArrayList<>())
          .add(quote.path("quote").asString());
    }
    List<Map<String, Object>> found = new ArrayList<>();
    byEvidence.forEach((evidenceId, wanted) -> {
      List<Integer> pages = located(c, evidenceId, wanted);
      for (int i = 0; i < pages.size(); i++) {
        found.add(
            Map.of(
                "evidenceId", evidenceId.toString(), "quote", wanted.get(i), "page", pages.get(i)));
      }
    });
    return found;
  }

  /** The page of each quote; refused if one does not stand in the evidence word for word. */
  private List<Integer> located(Call c, UUID evidenceId, List<String> quotes) {
    for (String quote : quotes) {
      if (CONTROL.matcher(quote).find()
          || !VisibleText.of(quote).equals(quote)
          || DlpRuleset.packaged().prohibited(quote)) {
        throw TextChecks.rejected("QUOTE_NOT_ALLOWED", "A quote contains data that is not allowed");
      }
    }
    List<Integer> pages = records.locate(evidenceId, c.run().assessmentId(), quotes);
    if (pages.contains(0)) {
      throw TextChecks.rejected("QUOTE_NOT_FOUND", "A quote does not stand in the evidence");
    }
    return pages;
  }

  private static void requireDate(String date) {
    try {
      LocalDate.parse(date);
    } catch (DateTimeParseException e) {
      throw ApiException.badRequest("INVALID_INPUT", "The date is not valid");
    }
  }

  private Set<UUID> own(Call c, String requirementId) {
    return evidence
        .basis(c.version().versionId(), requirementId)
        .map(EvidenceFacts.EvidenceBasis::evidenceIds)
        .orElse(Set.of());
  }

  /**
   * Raises an AI escalation on a requirement, or returns the live one: an AI call never cancels or
   * replaces a live review task, assigned or not (security review 1.6a M1).
   */
  private UUID escalate(Call c, String requirementId, String source, String reason) {
    for (ReviewTasks.LiveTask live : reviews.live(c.version().versionId())) {
      if (live.kind() == ReviewKind.AI_REVIEW_REQUEST && live.subjectRef().equals(requirementId)) {
        return live.reviewId();
      }
    }
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("source", source);
    payload.put("agentRunId", c.run().id().toString());
    // AI text, DLP- and vocabulary-checked; shown to reviewers as untrusted text.
    payload.put("untrustedReason", reason);
    return reviews.raise(
        new ReviewTasks.NewTask(
            c.run().assessmentId(),
            c.version().versionId(),
            c.version().productId(),
            ReviewKind.AI_REVIEW_REQUEST,
            "requirement",
            requirementId,
            c.run().initiatedBy(),
            payload));
  }

  private static List<Map<String, String>> citationList(JsonNode citations) {
    List<Map<String, String>> list = new ArrayList<>();
    for (JsonNode citation : citations) {
      list.add(
          Map.of("kind", citation.path("kind").asString(), "ref", citation.path("ref").asString()));
    }
    return list;
  }

  /** Cited evidence (the requirement's own, current) and cited catalogue requirements. */
  private record Citations(
      List<UUID> evidence, List<String> catalogue, List<Retrieval.Guidance> guidance) {}

  private Citations citations(Call c, String requirementId, JsonNode citations) {
    Set<UUID> own = own(c, requirementId);
    List<UUID> evidenceIds = new ArrayList<>();
    List<String> requirements = new ArrayList<>();
    List<Retrieval.Guidance> guidance = new ArrayList<>();
    for (JsonNode citation : citations) {
      String ref = citation.path("ref").asString();
      switch (citation.path("kind").asString()) {
        case "evidence" -> {
          UUID id = uuidOrReject(ref);
          if (!own.contains(id)) {
            throw TextChecks.rejected(
                "CITATION_EVIDENCE_NOT_OWN",
                "Cited evidence must be current evidence mapped to this requirement");
          }
          if (!evidenceIds.contains(id)) {
            evidenceIds.add(id);
          }
        }
        case "catalogue" -> {
          if (!catalogue.requirementExists(c.version().packVersionId(), ref)) {
            throw citationRejected();
          }
          if (!requirements.contains(ref)) {
            requirements.add(ref);
          }
        }
        case "knowledge" -> {
          Retrieval.Guidance section =
              retrieval
                  .cited(c.version().packVersionId(), ref)
                  .orElseThrow(Tools::citationRejected);
          if (!guidance.contains(section)) {
            guidance.add(section);
          }
        }
        default -> throw citationKindNotAvailable();
      }
    }
    return new Citations(evidenceIds, requirements, guidance);
  }

  private String trackedRequirement(Call c, String requirementId) {
    if (!proposals.tracks(c.version().versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    // A run for a part of the standard stays within it.
    List<String> batch = batches.of(c.run().id());
    if (!batch.isEmpty() && !batch.contains(requirementId)) {
      throw ApiException.notFound();
    }
    return requirementId;
  }

  private PackCatalogue.PackVersion pinnedPack(Call c) {
    return catalogue.version(c.version().packVersionId()).orElseThrow(ApiException::notFound);
  }

  private static void requirePack(PackCatalogue.PackVersion pack, String packId) {
    if (!pack.packId().equals(packId)) {
      throw ApiException.notFound();
    }
  }

  /** Scope decisions apply to the assessment's current version only. */
  private void requireCurrentVersion(Call c) {
    Optional<VersionContext> current = versions.current(c.run().assessmentId());
    if (current.isEmpty() || !current.get().versionId().equals(c.version().versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The run's assessment version is closed");
    }
  }

  private static int cursor(String cursor) {
    String decoded;
    try {
      decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
    } catch (IllegalArgumentException e) {
      throw invalidCursor();
    }
    if (!decoded.matches("o:[0-9]{1,6}")) {
      throw invalidCursor();
    }
    return Integer.parseInt(decoded.substring(2));
  }

  private static ApiException invalidCursor() {
    return ApiException.badRequest("INVALID_CURSOR", "The cursor is not valid");
  }

  private static UUID uuidOrReject(String ref) {
    try {
      UUID id = UUID.fromString(ref);
      if (id.toString().equals(ref)) {
        return id;
      }
    } catch (IllegalArgumentException e) {
      // Fall through: not a canonical UUID.
    }
    throw citationRejected();
  }

  private static ApiException citationRejected() {
    return TextChecks.rejected(
        "CITATION_UNRESOLVED", "Citations must resolve to this assessment's evidence or catalogue");
  }

  private static ApiException citationKindNotAvailable() {
    return TextChecks.rejected(
        "CITATION_KIND_NOT_AVAILABLE",
        "Only evidence and catalogue citations can be resolved in this increment");
  }

  private static Map<String, Object> verdict(AiProposals.Outcome outcome) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("verdict", outcome.verdict());
    data.put("resultingValue", outcome.resultingValue());
    data.put("reviewId", outcome.reviewId() == null ? null : outcome.reviewId().toString());
    data.put("violations", outcome.violations());
    return data;
  }
}
