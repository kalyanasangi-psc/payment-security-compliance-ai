package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.assessment.ScopeProposals;
import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.identityaccess.OboCall;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.rulesruntime.RuleEvaluations;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AiProposals;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.pack.rules.RuleResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Phase 1 tools (INTERNAL_TOOL_CONTRACTS.md, availability "implemented"). Every tool runs in
 * the token's tenant (RLS), on the run's own assessment version, and checks every id the model
 * supplies against it: ids of other tenants, assessments, products or packs are not found. Tools
 * only read or propose: statuses through the transition service with source {@code ai}, scope
 * decisions through the assessment module, escalations as review tasks. The caller (the dispatcher)
 * holds the run row lock and a transaction.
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

  /** What a tool runs with. */
  record Call(Run run, OboCall token, VersionContext version, JsonNode input) {}

  private static final int DEFAULT_PAGE = 50;

  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final RequirementStatuses statuses;
  private final AiProposals proposals;
  private final EvidenceFacts evidence;
  private final EvidenceRecords records;
  private final RuleEvaluations evaluations;
  private final ScopeProposals scopes;
  private final ReviewTasks reviews;
  private final AgentRunStore store;
  private final TextChecks text;
  private final JsonMapper json;

  Tools(
      VersionLookup versions,
      PackCatalogue catalogue,
      RequirementStatuses statuses,
      AiProposals proposals,
      EvidenceFacts evidence,
      EvidenceRecords records,
      RuleEvaluations evaluations,
      ScopeProposals scopes,
      ReviewTasks reviews,
      AgentRunStore store,
      TextChecks text,
      JsonMapper json) {
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.proposals = proposals;
    this.evidence = evidence;
    this.records = records;
    this.evaluations = evaluations;
    this.scopes = scopes;
    this.reviews = reviews;
    this.store = store;
    this.text = text;
    this.json = json;
  }

  Result execute(String tool, Call call) {
    return switch (tool) {
      case "get_requirement" -> getRequirement(call);
      case "get_applicable_requirements" -> applicableRequirements(call);
      case "get_evidence" -> getEvidence(call);
      case "validate_compliance_rule" -> validateRule(call);
      case "propose_applicability" -> proposeApplicability(call);
      case "save_draft_finding" -> saveDraftFinding(call);
      case "propose_scope_decision" -> proposeScope(call);
      case "propose_verification_result" -> proposeVerification(call);
      case "request_human_review" -> requestReview(call);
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
    data.put(
        "content",
        Map.of("ref", "evidence:" + evidenceId + ":v" + versionNo, "excerpts", List.of()));
    return new Result(UNTRUSTED, data, evidenceId.toString());
  }

  private Result validateRule(Call c) {
    String requirementId = trackedRequirement(c, c.input().path("requirementId").asString());
    Set<String> types = new HashSet<>();
    c.input().path("ruleTypes").forEach(t -> types.add(t.asString()));
    ObjectNode facts = json.createObjectNode();
    facts.set(
        "evidence",
        evidence
            .basis(c.version().versionId(), requirementId)
            .map(EvidenceFacts.EvidenceBasis::facts)
            .orElse(json.createObjectNode()));
    List<Map<String, Object>> results = new ArrayList<>();
    for (PackCatalogue.Rule rule : catalogue.rules(c.version().packVersionId(), requirementId)) {
      if (!types.isEmpty() && !types.contains(rule.ruleType())) {
        continue;
      }
      // Evaluated without recording: this tool is a read (security review 1.6a M3).
      RuleResult evaluation =
          evaluations.preview(rule.ruleVersionId(), c.version().rulesRuntime(), facts);
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("ruleId", rule.ruleId());
      item.put("ruleVersion", rule.ruleVersion());
      item.put("ruleType", rule.ruleType());
      item.put("result", evaluation.asExpected());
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
    return new Result(PLATFORM, verdict(outcome), requirementId);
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
            in.path("category").asString(),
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
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("verificationId", id.toString());
    data.put("outcome", outcome);
    data.put("reviewId", reviewId == null ? null : reviewId.toString());
    return new Result(PLATFORM, data, requirementId);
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
    if (!store.endSegment(c.run().id(), outcome, unreviewed)) {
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
  private record Citations(List<UUID> evidence, List<String> catalogue) {}

  private Citations citations(Call c, String requirementId, JsonNode citations) {
    Set<UUID> own =
        evidence
            .basis(c.version().versionId(), requirementId)
            .map(EvidenceFacts.EvidenceBasis::evidenceIds)
            .orElse(Set.of());
    List<UUID> evidenceIds = new ArrayList<>();
    List<String> requirements = new ArrayList<>();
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
        default -> throw citationKindNotAvailable();
      }
    }
    return new Citations(evidenceIds, requirements);
  }

  private String trackedRequirement(Call c, String requirementId) {
    if (!proposals.tracks(c.version().versionId(), requirementId)) {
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
