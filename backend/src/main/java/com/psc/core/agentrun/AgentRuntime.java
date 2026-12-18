package com.psc.core.agentrun;

import com.psc.core.identityaccess.OboToken;
import java.util.Map;
import java.util.UUID;

/**
 * Port from Core to the AI orchestration service (LLD §5.1; ADR-0003: only Core starts or resumes
 * runs). The 1.6b implementation calls {@code POST /internal/runs}, {@code POST
 * /internal/runs/{threadId}/resume} and {@code POST /internal/runs/{threadId}/cancel} over mTLS.
 *
 * <p>Token handling (ADR-0018 revs 3-4): the OBO token travels in its own field and the AI service
 * keeps it only in an in-memory map keyed by thread id; never in LangGraph {@code configurable},
 * state, metadata, checkpoints or logs. {@code configurable} and run metadata carry identifiers
 * only (thread id, assessment version id, graph version). Implementations must not log {@link
 * OboToken#value()}.
 *
 * <p><b>Failure contract.</b> Every failure of {@link #certificateThumbprint()}, {@link #start},
 * {@link #resume} and {@link #cancel} (connection refused, TLS failure, timeout, a 4xx or 5xx
 * answer, an unreadable response) must surface as {@link AgentRuntimeUnavailable} and never as any
 * other exception: Core calls the runtime after its transaction commits, outside any transaction,
 * and handles exactly that exception (a start or resume marks the run failed and answers 503; a
 * cancel is audited and stands). Callers deliberately catch nothing broader. Implementations do not
 * retry a start or resume themselves.
 */
public interface AgentRuntime {

  /**
   * The base64url SHA-256 thumbprint of the AI service certificate that will present this run's
   * tool calls; the token is bound to it ({@code cnf.x5t#S256}, RFC 8705).
   */
  String certificateThumbprint();

  /**
   * Start a run.
   *
   * @param input identifiers only (for example the subject requirement of a verification run)
   */
  record Start(
      UUID threadId,
      String graph,
      String graphVersion,
      UUID assessmentVersionId,
      Map<String, String> input,
      OboToken token) {

    public Start {
      input = Map.copyOf(input);
    }
  }

  /** Resume an interrupted run with a fresh token. */
  record Resume(UUID threadId, Map<String, String> decision, OboToken token) {

    public Resume {
      decision = Map.copyOf(decision);
    }
  }

  /**
   * Starts a run. Throws {@link AgentRuntimeUnavailable} when the AI service cannot take it; Core
   * then marks the already committed run failed and asks for the thread to be cancelled.
   */
  void start(Start start);

  void resume(Resume resume);

  /** Asks the AI service to stop the run at the next node boundary (best effort). */
  void cancel(UUID threadId);

  /** The AI service's answer to a stop (ADR-0003 amendment 2). */
  enum StopAnswer {
    /** 202: the segment's execution has returned (or never existed here); the fence is set. */
    CONFIRMED,
    /** 409 {@code STOPPING}: the old execution is still running; ask again later. */
    STOPPING
  }

  /**
   * Asks the AI service to stop the execution of the thread's segment {@code segment} (and every
   * earlier one) without closing the thread, so the run stays resumable (ADR-0003 amendment 2).
   * Anything but 202 or 409 {@code STOPPING} is {@link AgentRuntimeUnavailable}.
   */
  StopAnswer stop(UUID threadId, int segment);

  /**
   * The AI service is unavailable or refused the request: the only failure this port raises. A
   * refusal because the thread is already known or was cancelled before the start arrived (HTTP
   * 409, INTERNAL_TOOL_CONTRACTS.md §5) is marked {@link #conflict()}, so that it is audited as
   * such; it is handled exactly like any other failure (the run fails, no retry).
   */
  final class AgentRuntimeUnavailable extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final boolean conflict;

    private final String code;

    public AgentRuntimeUnavailable(String message) {
      this(message, null, false, null);
    }

    /** Wraps the underlying failure (timeout, I/O, unexpected answer) as the contract requires. */
    public AgentRuntimeUnavailable(String message, Throwable cause) {
      this(message, cause, false, null);
    }

    private AgentRuntimeUnavailable(
        String message, Throwable cause, boolean conflict, String code) {
      super(message, cause);
      this.conflict = conflict;
      this.code = code;
    }

    /** The AI service refused the request with 409 (thread known or already cancelled). */
    public static AgentRuntimeUnavailable conflict(String message) {
      return new AgentRuntimeUnavailable(message, null, true, null);
    }

    /**
     * A 409 with the problem {@code code} the AI service gave, when it was a well-formed code
     * (ADR-0003 amendment 2: {@code STOPPING}, {@code PREVIOUS_SEGMENT_ACTIVE}); nothing else of
     * the body is read.
     */
    public static AgentRuntimeUnavailable conflict(String message, String code) {
      return new AgentRuntimeUnavailable(message, null, true, code);
    }

    /** The problem code of a 409, or null. */
    public String code() {
      return code;
    }

    /** Whether the AI service answered 409 rather than being unreachable or answering otherwise. */
    public boolean conflict() {
      return conflict;
    }
  }
}
