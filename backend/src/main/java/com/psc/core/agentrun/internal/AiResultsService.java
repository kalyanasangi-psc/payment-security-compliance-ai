package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.agentrun.internal.persistence.AiRecordStore.Suggestion;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AiProposals;
import com.psc.core.transition.AiSuggestions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What the AI said about a requirement, and what people do with its suggestions (V30). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class AiResultsService implements AiSuggestions {

  /** Who may record what evidence shows, and so refuses a suggestion for it. */
  private static final Set<Role> ASSESSORS = Set.of(Role.INTERNAL_ASSESSOR, Role.EXTERNAL_ASSESSOR);

  /** Who may create a measure. */
  private static final Set<Role> PLANNERS =
      Set.of(Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.PRODUCT_OWNER);

  /**
   * {@code current}: false when evidence the AI read was replaced since. {@code startedByMe}: this
   * person started the run and may not accept its judgement (G15).
   */
  record ResultView(
      UUID suggestionId,
      String kind,
      String requirementId,
      UUID evidenceId,
      Integer evidenceVersion,
      String definitionId,
      JsonNode content,
      UUID runId,
      boolean current,
      boolean startedByMe,
      String createdAt) {}

  record Results(List<ResultView> items) {

    Results {
      items = List.copyOf(items);
    }
  }

  private final AiRecordStore store;
  private final VersionLookup versions;
  private final AiProposals statuses;
  private final AuditLog audit;
  private final JsonMapper json;

  AiResultsService(
      AiRecordStore store,
      VersionLookup versions,
      AiProposals statuses,
      AuditLog audit,
      JsonMapper json) {
    this.store = store;
    this.versions = versions;
    this.statuses = statuses;
    this.audit = audit;
    this.json = json;
  }

  Results ofRequirement(UUID assessmentId, String requirementId) {
    TenantContext me = TenantContextHolder.require();
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    if (!me.canAccess(version.productId(), version.assessmentId())
        || !statuses.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    return new Results(
        store.forRequirement(version.versionId(), requirementId).stream()
            .map(s ->
                new ResultView(
                    s.id(),
                    s.kind(),
                    s.requirementId(),
                    s.evidenceId(),
                    s.evidenceVersion(),
                    s.definitionId(),
                    json.readTree(s.contentJson()),
                    s.runId(),
                    s.current(),
                    me.userId().filter(s.startedBy()::equals).isPresent(),
                    s.createdAt().toInstant().toString()))
            .toList());
  }

  /** Sets a suggestion aside; only people who could have taken it over. */
  Map<String, Object> reject(UUID suggestionId) {
    TenantContext me = TenantContextHolder.require();
    Suggestion s = store.lock(suggestionId).orElseThrow(ApiException::notFound);
    VersionContext version = versions.byId(s.versionId()).orElseThrow(ApiException::notFound);
    if (!me.canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    if (!me.hasAnyRole("measure".equals(s.kind()) ? PLANNERS : ASSESSORS)) {
      throw ApiException.forbidden("FORBIDDEN", "Your role may not decide this suggestion");
    }
    decide(s, "rejected", null, x -> true);
    audit.record(
        "rejectAiSuggestion",
        AuditOutcome.SUCCESS,
        "ai_suggestion",
        suggestionId.toString(),
        Map.of(
            "kind", s.kind(), "requirementId", s.requirementId(), "runId", s.runId().toString()));
    return Map.of("suggestionId", suggestionId.toString(), "status", "rejected");
  }

  @Override
  public void takeOverAnswers(
      UUID suggestionId,
      UUID versionId,
      UUID evidenceVersionId,
      String definitionId,
      UUID readingId) {
    decide(
        store.lock(suggestionId).orElseThrow(AiResultsService::notOpen),
        "taken_over",
        readingId,
        s ->
            "answers".equals(s.kind())
                && s.versionId().equals(versionId)
                && evidenceVersionId.equals(s.evidenceVersionId())
                && definitionId.equals(s.definitionId()));
  }

  @Override
  public void takeOverMeasure(
      UUID suggestionId, UUID versionId, String requirementId, UUID remediationId) {
    decide(
        store.lock(suggestionId).orElseThrow(AiResultsService::notOpen),
        "taken_over",
        remediationId,
        s ->
            "measure".equals(s.kind())
                && s.versionId().equals(versionId)
                && s.requirementId().equals(requirementId));
  }

  private void decide(Suggestion s, String status, UUID resultId, Predicate<Suggestion> fits) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    if (!"open".equals(s.status())
        || !fits.test(s)
        || !store.decide(s.id(), status, me, resultId)) {
      throw notOpen();
    }
  }

  private static ApiException notOpen() {
    return ApiException.conflict(
        "SUGGESTION_NOT_OPEN", "This suggestion of the AI is not open any more");
  }
}
