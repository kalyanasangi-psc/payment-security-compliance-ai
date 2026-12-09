package com.psc.core.transition.internal;

import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.internal.guard.G09ScopeExclusionBasis;
import com.psc.core.transition.internal.guard.G12CompletionBlockers;
import com.psc.core.transition.internal.guard.G13RestrictedVocabulary;
import com.psc.core.transition.internal.guard.Violation;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link RequirementStatuses} and {@link Guardrails} for the assessment module. */
@Service
class RequirementStatusService implements RequirementStatuses, Guardrails {

  private final StatusStore store;
  private final TransitionService transitions;

  RequirementStatusService(StatusStore store, TransitionService transitions) {
    this.store = store;
    this.transitions = transitions;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public int enumerate(UUID versionId) {
    return store.enumerate(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Counts counts(UUID versionId) {
    return store.counts(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<String> undetermined(UUID versionId, int limit) {
    return store.undetermined(versionId, limit);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Map<String, Object>> export(UUID versionId, int versionNo) {
    List<Map<String, Object>> all = new ArrayList<>();
    Integer afterOrdinal = null;
    String afterId = null;
    while (true) {
      List<StatusStore.StatusRow> page = store.page(versionId, afterOrdinal, afterId, 500);
      page.forEach(row -> all.add(TransitionController.view(row, versionNo)));
      if (page.size() < 500) {
        return all;
      }
      StatusStore.StatusRow last = page.get(page.size() - 1);
      afterOrdinal = last.ordinal();
      afterId = last.status().requirementId();
    }
  }

  @Override
  public List<Map<String, String>> scopeDecision(String decision, String justification) {
    List<Violation> violations = new ArrayList<>();
    G09ScopeExclusionBasis.check(decision, justification, transitions.vocabulary())
        .ifPresent(violations::add);
    G13RestrictedVocabulary.check(justification, transitions.vocabulary())
        .ifPresent(violations::add);
    return violations.stream().map(Violation::asMap).toList();
  }

  @Override
  public List<Map<String, String>> freeText(String text) {
    return G13RestrictedVocabulary.check(text, transitions.vocabulary()).stream()
        .map(Violation::asMap)
        .toList();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Map<String, String>> completionBlockers(
      UUID versionId, int liveReviewTasks, boolean packDefective) {
    return G12CompletionBlockers.check(store.counts(versionId), liveReviewTasks, packDefective)
        .stream()
        .map(Violation::asMap)
        .toList();
  }
}
