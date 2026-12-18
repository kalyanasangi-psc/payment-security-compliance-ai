package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The local and test {@link AgentRuntime} until the HTTP client of 1.6b: records start, resume and
 * cancel requests in memory (bounded) so tests can drive the tool API as the AI service would.
 * Tokens stay in memory only and are never logged. The certificate the tokens are bound to is set
 * by the test (or configured for local runs).
 */
public final class RecordingAgentRuntime implements AgentRuntime {

  private static final int MAX = 200;

  private final AtomicReference<String> thumbprint;
  private final List<Start> starts = new ArrayList<>();
  private final List<Resume> resumes = new ArrayList<>();
  private final List<UUID> cancels = new ArrayList<>();
  private final List<String> stops = new ArrayList<>();
  private final java.util.Map<String, String> conflictCodes =
      new java.util.concurrent.ConcurrentHashMap<>();
  private final AtomicReference<StopAnswer> stopAnswer =
      new AtomicReference<>(StopAnswer.CONFIRMED);
  private final java.util.Set<String> failing = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> conflicting =
      java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final AtomicReference<Consumer<String>> probe = new AtomicReference<>(operation -> {});

  RecordingAgentRuntime(String thumbprint) {
    this.thumbprint = new AtomicReference<>(thumbprint);
  }

  /**
   * Makes the named operations ({@code start}, {@code resume}, {@code cancel}) fail as an
   * unavailable runtime would, until {@link #recover()} (tests of the after-commit handling).
   */
  public void failOn(String... operations) {
    failing.addAll(java.util.List.of(operations));
  }

  /**
   * Makes the named operations fail as an AI service answering 409 would (thread known or cancelled
   * before the start arrived), until {@link #recover()}.
   */
  public void conflictOn(String... operations) {
    conflicting.addAll(java.util.List.of(operations));
  }

  /**
   * Makes the named operation fail as an AI service answering 409 with this problem code would
   * (ADR-0003 amendment 2: {@code PREVIOUS_SEGMENT_ACTIVE}), until {@link #recover()}.
   */
  public void conflictOn(String operation, String code) {
    conflictCodes.put(operation, code);
  }

  /** The answer future stops get (202 by default), until {@link #recover()}. */
  public void answerStops(StopAnswer answer) {
    stopAnswer.set(answer);
  }

  public void recover() {
    failing.clear();
    conflicting.clear();
    conflictCodes.clear();
    stopAnswer.set(StopAnswer.CONFIRMED);
    probe.set(operation -> {});
  }

  /**
   * Runs {@code observer} on the calling thread at the start of every start, resume and cancel,
   * failing ones included, until {@link #recover()} (tests of where the runtime is called from).
   */
  public void observe(Consumer<String> observer) {
    probe.set(observer);
  }

  private void check(String operation) {
    probe.get().accept(operation);
    String code = conflictCodes.get(operation);
    if (code != null) {
      throw AgentRuntimeUnavailable.conflict("simulated runtime refusal: " + operation, code);
    }
    if (conflicting.contains(operation)) {
      throw AgentRuntimeUnavailable.conflict("simulated runtime refusal: " + operation);
    }
    if (failing.contains(operation)) {
      // Simulates a transport timeout wrapped as the port's failure contract requires.
      throw new AgentRuntimeUnavailable(
          "simulated runtime failure: " + operation,
          new java.net.http.HttpTimeoutException("simulated timeout"));
    }
  }

  /** Binds future tokens to this certificate thumbprint (base64url SHA-256). */
  public void bindCertificate(String certificateThumbprint) {
    thumbprint.set(certificateThumbprint);
  }

  @Override
  public String certificateThumbprint() {
    String value = thumbprint.get();
    if (value == null || value.isBlank()) {
      throw new AgentRuntimeUnavailable("no AI service certificate is configured");
    }
    return value;
  }

  @Override
  public synchronized void start(Start start) {
    check("start");
    trim(starts);
    starts.add(start);
  }

  @Override
  public synchronized void resume(Resume resume) {
    check("resume");
    trim(resumes);
    resumes.add(resume);
  }

  @Override
  public synchronized void cancel(UUID threadId) {
    check("cancel");
    trim(cancels);
    cancels.add(threadId);
  }

  @Override
  public synchronized StopAnswer stop(UUID threadId, int segment) {
    check("stop");
    trim(stops);
    stops.add(threadId + "#" + segment);
    return stopAnswer.get();
  }

  /** Whether a stop of the thread's segment was sent. */
  public synchronized boolean stopped(UUID threadId, int segment) {
    return stops.contains(threadId + "#" + segment);
  }

  /** The latest start of a thread, if recorded. */
  public synchronized Optional<Start> started(UUID threadId) {
    for (int i = starts.size() - 1; i >= 0; i--) {
      if (starts.get(i).threadId().equals(threadId)) {
        return Optional.of(starts.get(i));
      }
    }
    return Optional.empty();
  }

  /** The latest resume of a thread, if recorded. */
  public synchronized Optional<Resume> resumed(UUID threadId) {
    for (int i = resumes.size() - 1; i >= 0; i--) {
      if (resumes.get(i).threadId().equals(threadId)) {
        return Optional.of(resumes.get(i));
      }
    }
    return Optional.empty();
  }

  public synchronized boolean cancelled(UUID threadId) {
    return cancels.contains(threadId);
  }

  private static <T> void trim(List<T> list) {
    if (list.size() >= MAX) {
      list.remove(0);
    }
  }
}
