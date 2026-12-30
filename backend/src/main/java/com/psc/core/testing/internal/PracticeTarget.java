package com.psc.core.testing.internal;

import com.psc.core.shared.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The only address that can be tested: our own practice website on this machine (ADR-0022 amendment
 * 1). No setting adds another one; that is a change of this class. Without the port of the website,
 * or outside the local and test profiles, nothing can be tested at all.
 */
@Component
class PracticeTarget {

  static final String ADDRESS = "https://practice.psc.test:8443";

  private static final Duration TIMEOUT = Duration.ofSeconds(3);
  private static final Duration TURN = Duration.ofSeconds(15);
  private static final int MAX_BYTES = 200;

  /** A slow website must not hold up everybody else's requests. */
  private final Semaphore looks = new Semaphore(4);

  private final int port;
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(TIMEOUT)
          .followRedirects(HttpClient.Redirect.NEVER)
          .proxy(HttpClient.Builder.NO_PROXY)
          .build();

  PracticeTarget(Environment environment, @Value("${psc.testing.practice-port:0}") int port) {
    if (port != 0 && !environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException("psc.testing.practice-port needs the local or test profile");
    }
    this.port = port;
  }

  /** The addresses that can be planned. */
  List<String> addresses() {
    return port == 0 ? List.of() : List.of(ADDRESS);
  }

  static String path(UUID proofId) {
    return "/.well-known/psc-challenge/" + proofId;
  }

  static String location(String target, UUID proofId) {
    return target + path(proofId);
  }

  /**
   * Whether the website holds the challenge in the file of the proof. Only the exact text counts,
   * and only from the file itself: a redirect or an error page proves nothing.
   */
  boolean holds(String target, UUID proofId, String challenge) {
    if (!addresses().contains(target)) {
      return false;
    }
    if (!looks.tryAcquire()) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS,
          "TOO_MANY_PROOFS",
          "Too many proofs are checked right now. Try again in a few seconds");
    }
    return lookAndRelease(proofId, challenge);
  }

  /** The same for a test that is about to start: it waits for its turn instead of being refused. */
  boolean stillHolds(String target, UUID proofId, String challenge) {
    if (!addresses().contains(target)) {
      return false;
    }
    try {
      if (!looks.tryAcquire(TURN.toMillis(), TimeUnit.MILLISECONDS)) {
        return false;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
    return lookAndRelease(proofId, challenge);
  }

  private boolean lookAndRelease(UUID proofId, String challenge) {
    try {
      return look(proofId, challenge);
    } finally {
      looks.release();
    }
  }

  private boolean look(UUID proofId, String challenge) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path(proofId)))
            .timeout(TIMEOUT)
            .GET()
            .build();
    // The timeout of the request ends with its headers; this one covers the body too.
    var answer = http.sendAsync(request, info -> limited(info.statusCode()));
    try {
      return challenge.equals(answer.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).body().strip());
    } catch (ExecutionException | TimeoutException e) {
      answer.cancel(true);
      return false;
    } catch (InterruptedException e) {
      answer.cancel(true);
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static HttpResponse.BodySubscriber<String> limited(int status) {
    if (status != 200) {
      return HttpResponse.BodySubscribers.replacing("");
    }
    return HttpResponse.BodySubscribers.mapping(
        HttpResponse.BodySubscribers.limiting(
            HttpResponse.BodySubscribers.ofByteArray(), MAX_BYTES),
        bytes -> new String(bytes, StandardCharsets.UTF_8));
  }
}
