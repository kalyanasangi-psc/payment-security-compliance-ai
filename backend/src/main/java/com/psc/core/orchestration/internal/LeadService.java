package com.psc.core.orchestration.internal;

import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.LedRuns.Progress;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.orchestration.internal.persistence.LeadStore;
import com.psc.core.orchestration.internal.persistence.LeadStore.Lead;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.LifecycleConditions.Condition;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Switching "AI-led" on and off, and what a led assessment waits for. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadService {

  /**
   * @param available whether an AI service is connected at all
   * @param ledByMe whether Core works in the name of the caller
   * @param waiting code of what it waits for, null before the first look
   * @param waitingStep the lifecycle state this concerns, or null
   * @param messages what the next step still needs, as the caller may see it
   */
  record LeadView(
      boolean available,
      boolean led,
      boolean ledByMe,
      String since,
      String waiting,
      String waitingStep,
      List<String> messages,
      Progress progress) {

    LeadView {
      messages = List.copyOf(messages);
    }
  }

  private final LeadStore store;
  private final VersionLookup versions;
  private final LifecycleConditions conditions;
  private final LedRuns runs;
  private final AuditLog audit;

  LeadService(
      LeadStore store,
      VersionLookup versions,
      LifecycleConditions conditions,
      LedRuns runs,
      AuditLog audit) {
    this.store = store;
    this.versions = versions;
    this.conditions = conditions;
    this.runs = runs;
    this.audit = audit;
  }

  LeadView get(UUID assessmentId) {
    return view(visible(assessmentId));
  }

  LeadView set(UUID assessmentId, boolean led) {
    VersionContext version = visible(assessmentId);
    if (led) {
      if (TenantContextHolder.require().limitedToAssessments()) {
        throw ApiException.forbidden(
            "NOT_ELIGIBLE", "Your access is limited to single assessments");
      }
      if (version.immutable()) {
        throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      }
      if (!runs.available()) {
        throw ApiException.conflict("AI_NOT_CONNECTED", "No AI service is connected");
      }
      store.switchOn(version.versionId());
    } else {
      store.switchOff(version.versionId(), null);
    }
    audit.record(
        "setAiLead",
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        Map.of("led", String.valueOf(led)));
    return view(version);
  }

  private LeadView view(VersionContext version) {
    Optional<Lead> found = store.find(version.versionId());
    boolean led = found.map(Lead::led).orElse(false) && !version.immutable();
    Lead lead = found.orElse(null);
    List<String> messages =
        led && Wait.CONDITIONS.equals(lead.waiting())
            // Evaluated now and for the caller: a message can name parts of the architecture.
            ? conditions.evaluate(version, lead.waitingStep()).stream()
                .filter(Condition::blocks)
                .map(Condition::message)
                .toList()
            : List.of();
    String waiting = lead == null ? null : lead.waiting();
    if (led && Wait.CONDITIONS.equals(waiting) && messages.isEmpty()) {
      // Somebody has just done what was missing; Core notices it in a moment and goes on.
      waiting = Wait.AI_WORKING;
    }
    return new LeadView(
        runs.available(),
        led,
        led && TenantContextHolder.require().userId().filter(lead.userId()::equals).isPresent(),
        led ? lead.since().toInstant().toString() : null,
        waiting,
        led ? lead.waitingStep() : null,
        messages,
        runs.progress(version.versionId()));
  }

  private VersionContext visible(UUID assessmentId) {
    TenantContext context = TenantContextHolder.require();
    return versions
        .current(assessmentId)
        .filter(v -> context.canAccess(v.productId(), v.assessmentId()))
        .orElseThrow(ApiException::notFound);
  }
}
