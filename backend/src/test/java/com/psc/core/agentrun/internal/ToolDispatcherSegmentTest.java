package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.OboCall;
import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Security review 1.6a item 4: a resume between admission (step 1) and serving (under the run lock)
 * starts a new segment; the earlier segment's token is refused under the lock, recorded and
 * audited, and no tool runs.
 */
class ToolDispatcherSegmentTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

  private static Run run(UUID id, UUID thread, OboCall token, int segment) {
    OffsetDateTime now = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
    return new Run(
        id,
        UUID.randomUUID(),
        token.assessmentVersionId(),
        token.productScope().iterator().next(),
        thread,
        token.graph(),
        "0.2.0",
        "1",
        null,
        token.userId(),
        token.membershipId(),
        "running",
        3,
        segment,
        now,
        now.plusMinutes(30),
        now,
        null,
        1,
        java.util.List.of(),
        null,
        0);
  }

  @Test
  void aTokenOfTheSegmentBeforeAResumeIsRefusedUnderTheLock() {
    UUID runId = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    OboCall token =
        new OboCall(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            Set.of(UUID.randomUUID()),
            UUID.randomUUID(),
            thread,
            1,
            "scoping_applicability",
            new ToolCatalog(JSON).toolsFor(Graph.SCOPING_APPLICABILITY),
            UUID.randomUUID().toString(),
            NOW,
            NOW.plusSeconds(900),
            "A".repeat(43));
    AgentRunStore store = mock(AgentRunStore.class);
    // Admission sees segment 1; by the time the row is locked the run was resumed (segment 2).
    when(store.byThread(thread)).thenReturn(Optional.of(run(runId, thread, token, 1)));
    when(store.reserveCall(eq(runId), anyInt())).thenReturn(true);
    when(store.lock(runId)).thenReturn(Optional.of(run(runId, thread, token, 2)));
    Tools tools = mock(Tools.class);
    AuditLog audit = mock(AuditLog.class);
    TransactionTemplate inline =
        new TransactionTemplate() {
          private static final long serialVersionUID = 1L;

          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(null);
          }
        };
    ToolDispatcher dispatcher =
        new ToolDispatcher(
            store,
            mock(AiRecordStore.class),
            new ToolCatalog(JSON),
            tools,
            mock(VersionLookup.class),
            mock(OboIssuer.class),
            audit,
            inline,
            JSON,
            Clock.fixed(NOW, ZoneOffset.UTC));

    byte[] body = "{\"page\":{\"limit\":1}}".getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() ->
            dispatcher.dispatch(
                "get_applicable_requirements", token, UUID.randomUUID().toString(), body))
        .isInstanceOfSatisfying(
            ApiException.class, e -> assertThat(e.code()).isEqualTo("RUN_NOT_ACTIVE"));
    verify(tools, never()).execute(any(), any());
    ArgumentCaptor<AgentRunStore.NewCall> recorded =
        ArgumentCaptor.forClass(AgentRunStore.NewCall.class);
    verify(store).recordCall(recorded.capture());
    assertThat(recorded.getValue().success()).isFalse();
    assertThat(recorded.getValue().errorCode()).isEqualTo("RUN_NOT_ACTIVE");
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> details = ArgumentCaptor.forClass(Map.class);
    verify(audit)
        .record(
            eq("agentToolCall"),
            eq(AuditOutcome.DENIED),
            eq("agent_run"),
            eq(runId.toString()),
            details.capture());
    assertThat(details.getValue()).containsEntry("reason", "token_from_earlier_segment");
  }

  /**
   * Increment 1.7 L1: a call that waits on the run lock past {@code lock_timeout} (SQLSTATE 55P03,
   * uncategorized by Spring) is answered with the contract's 409 CONFLICT, and the stored call and
   * audit event carry that same code (security review of L1, M1).
   */
  @Test
  void aLockTimeoutOnTheRunIsTheContractsConflictRecordedAsSuch() {
    UUID runId = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    OboCall token =
        new OboCall(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            Set.of(UUID.randomUUID()),
            UUID.randomUUID(),
            thread,
            1,
            "scoping_applicability",
            new ToolCatalog(JSON).toolsFor(Graph.SCOPING_APPLICABILITY),
            UUID.randomUUID().toString(),
            NOW,
            NOW.plusSeconds(900),
            "A".repeat(43));
    AgentRunStore store = mock(AgentRunStore.class);
    when(store.byThread(thread)).thenReturn(Optional.of(run(runId, thread, token, 1)));
    when(store.reserveCall(eq(runId), anyInt())).thenReturn(true);
    when(store.lock(runId))
        .thenThrow(
            new org.springframework.jdbc.UncategorizedSQLException(
                "lock", "SELECT 1", new java.sql.SQLException("lock timeout", "55P03")));
    Tools tools = mock(Tools.class);
    AuditLog audit = mock(AuditLog.class);
    TransactionTemplate inline =
        new TransactionTemplate() {
          private static final long serialVersionUID = 1L;

          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(null);
          }
        };
    ToolDispatcher dispatcher =
        new ToolDispatcher(
            store,
            mock(AiRecordStore.class),
            new ToolCatalog(JSON),
            tools,
            mock(VersionLookup.class),
            mock(OboIssuer.class),
            audit,
            inline,
            JSON,
            Clock.fixed(NOW, ZoneOffset.UTC));

    byte[] body = "{\"page\":{\"limit\":1}}".getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() ->
            dispatcher.dispatch(
                "get_applicable_requirements", token, UUID.randomUUID().toString(), body))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.code()).isEqualTo("CONFLICT");
              assertThat(e.status().value()).isEqualTo(409);
            });
    verify(tools, never()).execute(any(), any());
    ArgumentCaptor<AgentRunStore.NewCall> recorded =
        ArgumentCaptor.forClass(AgentRunStore.NewCall.class);
    verify(store).recordCall(recorded.capture());
    assertThat(recorded.getValue().errorCode()).isEqualTo("CONFLICT");
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> details = ArgumentCaptor.forClass(Map.class);
    verify(audit)
        .record(
            eq("agentToolCall"),
            eq(AuditOutcome.DENIED),
            eq("agent_run"),
            eq(runId.toString()),
            details.capture());
    assertThat(details.getValue()).containsEntry("code", "CONFLICT");
  }
}
