package com.psc.core.discovery.internal;

import com.psc.core.discovery.internal.DiscoveryService.ChatView;
import com.psc.core.discovery.internal.DiscoveryService.FactsView;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The chat of an assessment and the facts about its environment (FR-DISC-01 to 03). */
@RestController
@RequestMapping("/api/v1/assessments/{assessmentId}")
class DiscoveryController {

  /** Body of postChatMessage. */
  record NewMessage(@NotNull @Size(min = 1, max = DiscoveryService.MAX_TEXT) String text) {}

  /** Body of recordCustomerFact; a value of null says "I do not know". */
  record NewFact(
      @NotNull @Pattern(regexp = "^(environment|component)\\.[a-z][a-z0-9_]{0,63}$") String fact,
      @Size(min = 1, max = 128) String component,
      JsonNode value) {}

  private final DiscoveryService discovery;
  private final Idempotency idempotency;
  private final Bodies bodies;

  DiscoveryController(DiscoveryService discovery, Idempotency idempotency, Bodies bodies) {
    this.discovery = discovery;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/chat/messages")
  @Authz("listChatMessages")
  @Transactional(readOnly = true)
  public ResponseEntity<ChatView> listChatMessages(@PathVariable UUID assessmentId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(discovery.chat(assessmentId));
  }

  @PostMapping("/chat/messages")
  @Authz("postChatMessage")
  @Transactional
  public ResponseEntity<Object> postChatMessage(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewMessage body = bodies.bind(raw, NewMessage.class);
    DiscoveryService.Kept message = DiscoveryService.keep(body.text());
    return idempotency.execute(
        "postChatMessage:" + assessmentId,
        key,
        message,
        HttpStatus.CREATED,
        () -> discovery.write(assessmentId, message));
  }

  @GetMapping("/facts")
  @Authz("listCustomerFacts")
  @Transactional(readOnly = true)
  public ResponseEntity<FactsView> listCustomerFacts(@PathVariable UUID assessmentId) {
    // Holds passages of the chat and of evidence.
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(discovery.facts(assessmentId));
  }

  @PostMapping("/facts")
  @Authz("recordCustomerFact")
  @Transactional
  public ResponseEntity<Object> recordCustomerFact(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewFact body = bodies.bind(raw, NewFact.class);
    JsonNode value = body.value() == null || body.value().isNull() ? null : body.value();
    return idempotency.execute(
        "recordCustomerFact:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> discovery.record(assessmentId, body.fact(), body.component(), value));
  }
}
