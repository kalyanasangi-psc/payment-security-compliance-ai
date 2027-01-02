package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.OboCall;
import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.identityaccess.OboToken;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Serves one tool call (INTERNAL_TOOL_CONTRACTS.md §1). The listener has already verified the AI
 * service certificate, the OBO token, its certificate binding and thread, and the principal's
 * membership, and has bound the token's tenant. Here, in order:
 *
 * <ol>
 *   <li>the token's run exists in that tenant and matches the token (version, graph, principal,
 *       membership, product), is running and inside its segment; the call is counted against the
 *       run cap (500, the last 10 only for its end), in its own transaction so refused calls count
 *       too;
 *   <li>the tool is in the token's {@code tools[]} and, independently, permitted by the graph's
 *       scopes; it is implemented (otherwise 404 TOOL_NOT_AVAILABLE);
 *   <li>Idempotency-Key, strict JSON (no duplicate keys), the contract's input schema, the per-tool
 *       limit and the segment's response budget;
 *   <li>idempotent replay, then the tool itself, with the run row locked; the response is capped at
 *       64 KB and wrapped as {@code {trust, data}}.
 * </ol>
 *
 * Every call is recorded and audited with run, tool and outcome, never content. A refused call
 * changes nothing but its own record and the run's counter.
 */
@Component
class ToolDispatcher {

  static final String ACTION = "agentToolCall";
  static final String REFRESH = "refresh_obo";
  static final String RECORD_CALL = "record_ai_call";
  static final int MAX_CALLS = 500;

  /**
   * Of these, kept for the end of the run: at its limit it can still say so and name what is left.
   */
  static final int KEPT_CALLS = 10;

  private static final Set<String> MAY_USE_KEPT = Set.of("complete_run", REFRESH);
  static final int MAX_REPORTS = 1000;

  /** How long after a run ended its last model calls may be reported. */
  static final Duration LATE_REPORTS = Duration.ofMinutes(5);

  static final int MAX_RESPONSE_BYTES = 64 * 1024;
  static final long MAX_SEGMENT_BYTES = 2L * 1024 * 1024;

  private static final Pattern TOOL_NAME = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");

  private final AgentRunStore store;
  private final AiRecordStore records;
  private final ToolCatalog catalog;
  private final Tools tools;
  private final VersionLookup versions;
  private final OboIssuer issuer;
  private final AuditLog audit;
  private final TransactionTemplate transactions;
  private final JsonMapper json;
  private final Clock clock;
  private final JsonMapper strict =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  ToolDispatcher(
      AgentRunStore store,
      AiRecordStore records,
      ToolCatalog catalog,
      Tools tools,
      VersionLookup versions,
      OboIssuer issuer,
      AuditLog audit,
      TransactionTemplate transactions,
      JsonMapper json,
      Clock clock) {
    this.store = store;
    this.records = records;
    this.catalog = catalog;
    this.tools = tools;
    this.versions = versions;
    this.issuer = issuer;
    this.audit = audit;
    this.transactions = transactions;
    this.json = json;
    this.clock = clock;
  }

  /** A refused call before its run is known: audited, never recorded against a run. */
  private record Attempt(Run run, String tool, UUID key, String sha256) {}

  ResponseEntity<Object> dispatch(String name, OboCall token, String keyHeader, byte[] body) {
    String tool = TOOL_NAME.matcher(name).matches() ? name : "invalid";
    String sha256 = sha256(body == null ? new byte[0] : body);
    Run run;
    try {
      run = transactions.execute(s -> admit(token, tool));
    } catch (ApiException e) {
      auditUnknownRun(token, tool, e);
      throw toolError(e);
    } catch (DataAccessException e) {
      if (!DatabaseRefusals.lockNotAvailable(e)) {
        throw e;
      }
      // Admission waited too long on the run row (lock_timeout, 1.7 L1): the contract's CONFLICT.
      ApiException conflict = runBusy();
      auditUnknownRun(token, tool, conflict);
      throw conflict;
    }
    UUID key = parseKey(keyHeader);
    Attempt attempt = new Attempt(run, tool, key, sha256);
    try {
      return transactions.execute(s -> serve(attempt, token, body));
    } catch (ApiException e) {
      ApiException mapped = toolError(e);
      transactions.executeWithoutResult(s -> recordRefusal(attempt, token, e, mapped));
      throw mapped;
    } catch (DuplicateKeyException e) {
      // A concurrent call with the same Idempotency-Key won.
      ApiException conflict =
          ApiException.conflict("CONFLICT", "A call with this Idempotency-Key is in progress");
      transactions.executeWithoutResult(s -> recordRefusal(attempt, token, conflict, conflict));
      throw conflict;
    } catch (DataAccessException e) {
      if (!DatabaseRefusals.lockNotAvailable(e)) {
        recordFailure(attempt, token);
        throw e;
      }
      // Another call held the run lock past lock_timeout (1.7 L1): recorded, audited and answered
      // with the contract's CONFLICT, the same code that is stored.
      ApiException conflict = runBusy();
      transactions.executeWithoutResult(s -> recordRefusal(attempt, token, conflict, conflict));
      throw conflict;
    } catch (IllegalStateException e) {
      recordFailure(attempt, token);
      throw e;
    }
  }

  private static ApiException runBusy() {
    return ApiException.conflict("CONFLICT", "Another call on this run is in progress; retry");
  }

  /** Unexpected failures are recorded and audited too, then answered 500 (review 1.6a L3). */
  private void recordFailure(Attempt attempt, OboCall token) {
    ApiException failed =
        new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected error");
    transactions.executeWithoutResult(s -> recordRefusal(attempt, token, failed, failed));
  }

  /** Step 1: the token's run, active, and counted against the run cap. */
  private Run admit(OboCall token, String tool) {
    Run run = store.byThread(token.threadId()).orElseThrow(() -> refused("run_not_found"));
    if (!run.versionId().equals(token.assessmentVersionId())
        || !run.graph().equals(token.graph())
        || !run.initiatedBy().equals(token.userId())
        || !run.membershipId().equals(token.membershipId())
        || !token.productScope().equals(Set.of(run.productId()))) {
      throw refused("token_not_for_run");
    }
    boolean report = RECORD_CALL.equals(tool);
    if (!"running".equals(run.status()) && !(report && justEnded(run))) {
      throw inactive("run_not_running");
    }
    // A token of an earlier segment stops working when the run is resumed (review 1.6a L2).
    if (token.segment() != run.segmentNo()) {
      throw inactive("token_from_earlier_segment");
    }
    // A token never carries more than its graph's tools; anything else is not Core's token.
    Graph graph = Graph.byCode(run.graph()).orElseThrow(() -> forbidden("unknown_graph"));
    if (!catalog.toolsFor(graph).containsAll(token.tools())) {
      throw forbidden("token_tools_exceed_graph");
    }
    if (!report && !run.segmentEndsAt().toInstant().isAfter(clock.instant())) {
      throw inactive("run_segment_ended");
    }
    // Reports of model calls have a cap of their own, so they take nothing from the run's tools.
    int cap = MAY_USE_KEPT.contains(tool) ? MAX_CALLS : MAX_CALLS - KEPT_CALLS;
    if (report ? !reportFits(run) : !store.reserveCall(run.id(), cap)) {
      throw quota("run_call_cap");
    }
    return run;
  }

  /** An ended run is never changed: its reports are counted from what was recorded. */
  private boolean reportFits(Run run) {
    return "running".equals(run.status())
        ? store.reserveReport(run.id(), MAX_REPORTS)
        : store.successfulCalls(run.id(), RECORD_CALL) < MAX_REPORTS;
  }

  /**
   * A model call that was under way when its run was cancelled or stopped cost money too. For a
   * short time its report, and nothing else, is accepted (V33 checks the same).
   */
  private boolean justEnded(Run run) {
    OffsetDateTime end = run.endedAt() == null ? run.segmentEndsAt() : run.endedAt();
    return end.toInstant().plus(LATE_REPORTS).isAfter(clock.instant());
  }

  /** Steps 2-4 in one transaction with the run locked. */
  private ResponseEntity<Object> serve(Attempt attempt, OboCall token, byte[] body) {
    Run run = store.lock(attempt.run().id()).orElseThrow(() -> refused("run_not_found"));
    if (!"running".equals(run.status())
        && !(RECORD_CALL.equals(attempt.tool()) && justEnded(run))) {
      throw inactive("run_not_running");
    }
    // Re-checked under the lock: a resume between admission and here starts a new segment.
    if (token.segment() != run.segmentNo()) {
      throw inactive("token_from_earlier_segment");
    }
    if (attempt.key() == null) {
      throw invalid(List.of(": Idempotency-Key must be a UUID"));
    }
    if (REFRESH.equals(attempt.tool())) {
      return refresh(attempt, run, token, body);
    }
    if (RECORD_CALL.equals(attempt.tool())) {
      return recordModelCall(attempt, run, token, body);
    }
    ToolCatalog.Tool tool =
        catalog
            .tool(attempt.tool())
            .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such tool"));
    if (!token.tools().contains(tool.name())) {
      throw forbidden("tool_not_in_token");
    }
    Graph graph = Graph.byCode(run.graph()).orElseThrow(() -> forbidden("unknown_graph"));
    if (!catalog.permits(graph, tool.name())) {
      throw forbidden("tool_not_in_graph_scope");
    }
    if (!tool.implemented()) {
      throw new ApiException(
          HttpStatus.NOT_FOUND, "TOOL_NOT_AVAILABLE", "The tool is not available yet");
    }
    JsonNode input = parse(body);
    List<String> problems = tool.input().orElseThrow().validate(input);
    if (!problems.isEmpty()) {
      throw invalid(problems);
    }
    // Replay first: a stored result is returned even at a limit (review 1.6a L4).
    Optional<AgentRunStore.Stored> stored = store.stored(run.id(), tool.name(), attempt.key());
    if (stored.isPresent()) {
      // A segment's end is never taken as the end of a later segment (ADR-0003 amendment 2,
      // round 2 L2): an earlier segment's stored complete_run is refused, not replayed.
      if ("complete_run".equals(tool.name()) && stored.get().segmentNo() != run.segmentNo()) {
        throw inactive("run_not_running");
      }
      if (!stored.get().requestSha256().equals(attempt.sha256())) {
        ApiException reused =
            ApiException.conflict(
                "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used with a different request");
        // The committed result of this run's own call (identifiers and verdicts only), so a
        // re-executed step whose model text changed records the call as made (ADR-0003 am. 2).
        if (stored.get().responseJson() != null && !"complete_run".equals(tool.name())) {
          reused.withProperty("storedResult", json.readTree(stored.get().responseJson()));
        }
        throw reused;
      }
      if (stored.get().responseJson() != null) {
        auditCall(run, token, tool.name(), "replayed", null);
        return ResponseEntity.ok(json.readTree(stored.get().responseJson()));
      }
      // Read tools keep no response: re-executed below and counted like any read.
    }
    if (tool.perRunLimit() != null
        && store.successfulCalls(run.id(), tool.name()) >= tool.perRunLimit()) {
      throw quota("per_tool_limit");
    }
    if (store.segmentBytes(run.id(), run.segmentNo()) >= MAX_SEGMENT_BYTES) {
      throw quota("segment_response_budget");
    }
    VersionContext version =
        versions.byId(run.versionId()).orElseThrow(() -> refused("version_not_found"));
    Tools.Result result = tools.execute(tool.name(), new Tools.Call(run, token, version, input));
    Map<String, Object> envelope = new LinkedHashMap<>();
    envelope.put("trust", result.trust());
    envelope.put("data", result.data());
    String response = json.writeValueAsString(envelope);
    int bytes = response.getBytes(StandardCharsets.UTF_8).length;
    if (bytes > MAX_RESPONSE_BYTES) {
      throw quota("response_too_large");
    }
    // A re-run read is recorded without its key (the first call keeps it), so its bytes count.
    store.recordCall(
        new AgentRunStore.NewCall(
            run.id(),
            run.segmentNo(),
            tool.name(),
            stored.isPresent() ? null : attempt.key(),
            attempt.sha256(),
            true,
            200,
            null,
            subject(result.subjectRef()),
            tool.stateChanging() ? response : null,
            bytes,
            token.jti()));
    auditCall(
        run, token, tool.name(), "success", result.subjectRef(), new HashMap<>(result.audit()));
    return ResponseEntity.ok(json.readTree(response));
  }

  /**
   * {@code refresh_obo}: a fresh token for the same run, with the presented token's tools as still
   * permitted by the graph (never more), ending no later than the segment. Its response carries a
   * token, so it is never stored for replay.
   */
  private ResponseEntity<Object> refresh(Attempt attempt, Run run, OboCall token, byte[] body) {
    JsonNode input = parse(body);
    if (!input.isEmpty()) {
      throw invalid(List.of(": additionalProperties"));
    }
    Graph graph = Graph.byCode(run.graph()).orElseThrow(() -> forbidden("unknown_graph"));
    List<String> granted =
        token.tools().stream().filter(t -> catalog.permits(graph, t)).sorted().toList();
    OboToken fresh;
    try {
      fresh =
          issuer.mint(
              new OboIssuer.Grant(
                  token.tenantId(),
                  token.userId(),
                  token.membershipId(),
                  token.productScope(),
                  token.assessmentVersionId(),
                  token.threadId(),
                  token.segment(),
                  token.graph(),
                  granted,
                  token.certificateThumbprint(),
                  run.segmentEndsAt().toInstant()));
    } catch (IllegalArgumentException e) {
      throw inactive("run_segment_ended");
    }
    store.recordCall(
        new AgentRunStore.NewCall(
            run.id(),
            run.segmentNo(),
            REFRESH,
            attempt.key(),
            attempt.sha256(),
            true,
            200,
            null,
            null,
            null,
            0,
            token.jti()));
    Map<String, String> details = new HashMap<>();
    details.put("newJti", fresh.jti());
    auditCall(run, token, REFRESH, "success", null, details);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("token", fresh.value());
    data.put("expiresAt", fresh.expiresAt().toString());
    data.put("tools", granted);
    Map<String, Object> envelope = new LinkedHashMap<>();
    envelope.put("trust", Tools.PLATFORM);
    envelope.put("data", data);
    return ResponseEntity.ok(envelope);
  }

  /**
   * {@code record_ai_call}: what one call of a model used, reported by the AI service itself. Not a
   * tool: no token lists it and no model can ask for it. Counts and versions only.
   */
  private ResponseEntity<Object> recordModelCall(
      Attempt attempt, Run run, OboCall token, byte[] body) {
    JsonNode input = parse(body);
    List<String> problems = catalog.modelCall().validate(input);
    if (!problems.isEmpty()) {
      throw invalid(problems);
    }
    ResponseEntity<Object> recorded =
        ResponseEntity.ok(Map.of("trust", Tools.PLATFORM, "data", Map.of("recorded", true)));
    Optional<AgentRunStore.Stored> stored = store.stored(run.id(), RECORD_CALL, attempt.key());
    if (stored.isPresent()) {
      if (!stored.get().requestSha256().equals(attempt.sha256())) {
        throw ApiException.conflict(
            "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used with a different request");
      }
      auditCall(run, token, RECORD_CALL, "replayed", null);
      return recorded;
    }
    records.insertCall(
        new AiRecordStore.NewCall(
            run.versionId(),
            run.id(),
            input.has("requirementId") ? input.path("requirementId").asString() : null,
            input.path("task").asString(),
            input.path("model").asString(),
            input.path("modelVersion").asString(),
            input.path("promptVersion").asString(),
            input.path("promptDigest").asString(),
            input.path("tokensIn").asInt(),
            input.path("tokensOut").asInt(),
            input.path("costMicros").asLong(),
            input.path("attempts").asInt(),
            input.path("withheldUnits").asInt(),
            input.path("latencyMs").asInt(),
            input.path("outcome").asString()));
    store.recordCall(
        new AgentRunStore.NewCall(
            run.id(),
            run.segmentNo(),
            RECORD_CALL,
            attempt.key(),
            attempt.sha256(),
            true,
            200,
            null,
            null,
            null,
            0,
            token.jti()));
    auditCall(run, token, RECORD_CALL, "success", null);
    return recorded;
  }

  private JsonNode parse(byte[] body) {
    if (body == null || body.length == 0) {
      throw invalid(List.of(": body required"));
    }
    try {
      JsonNode node = strict.readTree(body);
      if (node == null || !node.isObject()) {
        throw invalid(List.of(": type"));
      }
      return node;
    } catch (JacksonException e) {
      throw invalid(List.of(": not strict JSON"));
    }
  }

  private static UUID parseKey(String header) {
    if (header != null && header.length() == 36) {
      try {
        UUID key = UUID.fromString(header);
        if (key.toString().equals(header)) {
          return key;
        }
      } catch (IllegalArgumentException e) {
        // Refused below.
      }
    }
    return null;
  }

  // ---------- Records and audit ----------

  private void recordRefusal(Attempt attempt, OboCall token, ApiException cause, ApiException out) {
    store.recordCall(
        new AgentRunStore.NewCall(
            attempt.run().id(),
            attempt.run().segmentNo(),
            "invalid".equals(attempt.tool()) ? "invalid_tool_name" : attempt.tool(),
            attempt.key(),
            attempt.sha256(),
            false,
            out.status().value(),
            out.code(),
            null,
            null,
            0,
            token.jti()));
    Map<String, String> details = new HashMap<>();
    details.put("reason", reason(cause));
    details.put("code", out.code());
    auditDenied(attempt.run().id().toString(), token, attempt.tool(), details);
  }

  private void auditUnknownRun(OboCall token, String tool, ApiException e) {
    Map<String, String> details = new HashMap<>();
    details.put("reason", reason(e));
    details.put("code", toolError(e).code());
    transactions.executeWithoutResult(
        s -> auditDenied("thread:" + token.threadId(), token, tool, details));
  }

  private void auditDenied(
      String subject, OboCall token, String tool, Map<String, String> details) {
    details.put("tool", tool);
    details.put("threadId", token.threadId().toString());
    details.put("graph", token.graph());
    details.put("jti", token.jti());
    details.put("outcome", "rejected");
    audit.record(ACTION, AuditOutcome.DENIED, "agent_run", subject, details);
  }

  private void auditCall(Run run, OboCall token, String tool, String outcome, String subject) {
    auditCall(run, token, tool, outcome, subject, new HashMap<>());
  }

  private void auditCall(
      Run run,
      OboCall token,
      String tool,
      String outcome,
      String subject,
      Map<String, String> details) {
    details.put("tool", tool);
    details.put("threadId", run.threadId().toString());
    details.put("graph", run.graph());
    details.put("jti", token.jti());
    details.put("outcome", outcome);
    if (subject != null) {
      details.put("subjectRef", subject);
    }
    audit.record(ACTION, AuditOutcome.SUCCESS, "agent_run", run.id().toString(), details);
  }

  private static String subject(String ref) {
    return ref == null || ref.length() > 128 ? null : ref;
  }

  /** The internal reason of a refusal, for the audit trail (a code, never content). */
  private static String reason(ApiException e) {
    for (Throwable s : e.getSuppressed()) {
      if (s instanceof Refusal r) {
        return r.reason;
      }
    }
    return e.code().toLowerCase(java.util.Locale.ROOT);
  }

  // ---------- Errors ----------

  /** A refusal with an audit reason distinct from its public code. */
  private static final class Refusal extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient String reason;

    private Refusal(String reason) {
      this.reason = reason;
    }
  }

  private static ApiException withReason(
      HttpStatus status, String code, String detail, String reason) {
    ApiException e = new ApiException(status, code, detail);
    e.addSuppressed(new Refusal(reason));
    return e;
  }

  private static ApiException refused(String reason) {
    return withReason(HttpStatus.FORBIDDEN, "FORBIDDEN", "The run is not active", reason);
  }

  /**
   * The run cannot act now: not running, a token of an earlier segment, or past its segment's
   * deadline (ADR-0003 amendment 2). One code the AI service treats as the end of its segment.
   */
  private static ApiException inactive(String reason) {
    return withReason(HttpStatus.FORBIDDEN, "RUN_NOT_ACTIVE", "The run is not active", reason);
  }

  private static ApiException forbidden(String reason) {
    return withReason(HttpStatus.FORBIDDEN, "FORBIDDEN", "The tool is not allowed", reason);
  }

  private static ApiException quota(String reason) {
    return withReason(
        HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED", "A run or tool limit was reached", reason);
  }

  private static ApiException invalid(List<String> problems) {
    return ApiException.of(
        HttpStatus.BAD_REQUEST,
        "INVALID_INPUT",
        "The tool input does not match its schema",
        problems.stream()
            .limit(20)
            .map(p -> Map.of("code", "INVALID_INPUT", "message", p))
            .toList());
  }

  /** Maps module errors onto the stable tool codes (INTERNAL_TOOL_CONTRACTS §1). */
  static ApiException toolError(ApiException e) {
    String code = e.code();
    String mapped =
        switch (e.status()) {
          case NOT_FOUND -> "TOOL_NOT_AVAILABLE".equals(code) ? code : "NOT_FOUND";
          case BAD_REQUEST -> "INVALID_INPUT";
          case FORBIDDEN -> "RUN_NOT_ACTIVE".equals(code) ? code : "FORBIDDEN";
          case UNPROCESSABLE_CONTENT -> "GUARDRAIL_REJECTED";
          case CONFLICT, PRECONDITION_FAILED ->
              "VERSION_IMMUTABLE".equals(code) || "IDEMPOTENCY_KEY_REUSED".equals(code)
                  ? code
                  : "CONFLICT";
          case TOO_MANY_REQUESTS -> "QUOTA_EXCEEDED";
          default -> code;
        };
    HttpStatus status =
        e.status() == HttpStatus.PRECONDITION_FAILED ? HttpStatus.CONFLICT : e.status();
    if (mapped.equals(code) && status == e.status()) {
      return e;
    }
    ApiException out = ApiException.of(status, mapped, e.getMessage(), e.violations());
    for (Throwable s : e.getSuppressed()) {
      out.addSuppressed(s);
    }
    return out;
  }

  private static String sha256(byte[] body) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
