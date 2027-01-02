package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.shared.events.EventEnvelope;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Tells whoever started an AI run that it finished, or that it stopped and needs them. */
@Component
class AgentRunNotices implements NoticeSource {

  private final AgentRunStore store;

  AgentRunNotices(AgentRunStore store) {
    this.store = store;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of("agent_run");
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    return store.byId(UUID.fromString(event.subjectId())).stream()
        // The chat answers in place; its runs last seconds and nobody waits elsewhere.
        .filter(run -> !Graph.DISCOVERY.code().equals(run.graph()))
        .filter(run -> kind(run) != null)
        // Core goes on by itself there; what waits for the person is a task or on the screen.
        .filter(run -> !store.led(run))
        .map(run ->
            new Notice(
                run.initiatedBy(),
                kind(run),
                run.id(),
                run.assessmentId(),
                run.productId(),
                run.subjectRequirementId()))
        .toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return subjectIds.stream()
        .flatMap(id -> store.byId(id).stream())
        .filter(run -> kind == kind(run))
        .filter(run ->
            run.initiatedBy().equals(member.userId()) && member.canAccessProduct(run.productId()))
        .map(Run::id)
        .collect(Collectors.toSet());
  }

  /** Null while it runs and for one that somebody cancelled. */
  private static NoticeKind kind(Run run) {
    return switch (run.status()) {
      case "completed" -> NoticeKind.AI_RUN_FINISHED;
      case "failed", "interrupted" -> NoticeKind.AI_RUN_ATTENTION;
      default -> null;
    };
  }
}
