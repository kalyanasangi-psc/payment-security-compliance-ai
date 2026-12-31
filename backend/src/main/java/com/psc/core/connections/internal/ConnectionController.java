package com.psc.core.connections.internal;

import com.psc.core.connections.internal.ConnectionService.ConnectionView;
import com.psc.core.connections.internal.ConnectionService.JobView;
import com.psc.core.connections.internal.ConnectionService.PlanView;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Connections, what is collected through them, and their jobs (FR-COL-01/02/08). */
@RestController
@RequestMapping("/api/v1")
class ConnectionController {

  /** Body of createConnection. */
  record NewConnection(
      @NotNull UUID environmentId,
      @NotNull @Size(min = 1, max = 100) @Pattern(regexp = "^[^\\p{Cntrl}]*\\S[^\\p{Cntrl}]*$")
          String name,
      @NotNull @Pattern(regexp = "^(github|jenkins)$") String provider,
      @Size(min = 8, max = 300) @Pattern(regexp = "^[\\x21-\\x7e]+$") String baseUrl,
      @NotNull @Size(min = 1, max = 200) String resource,
      @NotNull @Size(min = 8, max = 8192) @Pattern(regexp = "^[\\x21-\\x7e]+$") String credential) {

    @Override
    public String toString() {
      return "NewConnection[" + provider + "]"; // never the credential
    }
  }

  /** Body of setConnectionPaused. */
  record Paused(@NotNull Boolean paused) {}

  /** Body of saveCollectionPlan. */
  record NewPlan(
      @NotNull UUID assessmentId,
      @NotNull @Pattern(regexp = "^[a-z][a-z0-9_]{0,31}\\.[a-z][a-z0-9_]{0,63}$") String capability,
      @NotNull @Size(min = 1, max = 50)
          List<@NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String>
              requirementIds,
      @NotNull @Pattern(regexp = "^(manual|daily|weekly)$") String schedule) {}

  record Providers(List<Catalogue.Provider> items) {

    Providers {
      items = List.copyOf(items);
    }
  }

  record Plans(List<PlanView> items) {

    Plans {
      items = List.copyOf(items);
    }
  }

  private final ConnectionService connections;
  private final Catalogue catalogue;
  private final Idempotency idempotency;
  private final Bodies bodies;
  private final StepUp stepUp;

  ConnectionController(
      ConnectionService connections,
      Catalogue catalogue,
      Idempotency idempotency,
      Bodies bodies,
      StepUp stepUp) {
    this.connections = connections;
    this.catalogue = catalogue;
    this.idempotency = idempotency;
    this.bodies = bodies;
    this.stepUp = stepUp;
  }

  @GetMapping("/connection-providers")
  @Authz("listConnectionProviders")
  public Providers listConnectionProviders() {
    return new Providers(catalogue.all());
  }

  @GetMapping("/connections")
  @Authz("listConnections")
  @Transactional(readOnly = true)
  public List<ConnectionView> listConnections(@RequestParam(required = false) UUID productId) {
    return connections.list(productId);
  }

  @PostMapping("/connections")
  @Authz("createConnection")
  @Transactional
  public ResponseEntity<Object> createConnection(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    NewConnection body = bodies.bind(raw, NewConnection.class);
    // Both the key and the passkey's challenge keep a hash of the request. A weak password could be
    // guessed from one, so the credential is left out (ADR-0023 amendment 2).
    ObjectNode request = (ObjectNode) raw.deepCopy();
    request.remove("credential");
    // A name is stored without card data and secrets; no checksum of them stays either.
    ObjectNode kept = request.deepCopy();
    kept.put("name", DlpRuleset.packaged().storable(body.name()));
    return idempotency.execute(
        "createConnection",
        key,
        kept,
        HttpStatus.CREATED,
        () -> {
          stepUp.verify("createConnection", "connection", "new", request, assertion);
          return connections.create(
              body.environmentId(),
              body.name().strip(),
              body.provider(),
              body.baseUrl(),
              body.resource(),
              body.credential());
        });
  }

  @DeleteMapping("/connections/{connectionId}")
  @Authz("deleteConnection")
  @Transactional
  public ResponseEntity<Void> deleteConnection(
      @PathVariable UUID connectionId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion) {
    stepUp.verify("deleteConnection", "connection", connectionId.toString(), Map.of(), assertion);
    connections.delete(connectionId);
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/connections/{connectionId}/pause")
  @Authz("setConnectionPaused")
  @Transactional
  public ConnectionView setConnectionPaused(
      @PathVariable UUID connectionId, @RequestBody JsonNode raw) {
    return connections.setPaused(connectionId, bodies.bind(raw, Paused.class).paused());
  }

  @PostMapping("/connections/{connectionId}/verification")
  @Authz("verifyConnection")
  @Transactional
  public ResponseEntity<Object> verifyConnection(
      @PathVariable UUID connectionId, @RequestHeader("Idempotency-Key") UUID key) {
    return idempotency.execute(
        "verifyConnection:" + connectionId,
        key,
        "",
        HttpStatus.ACCEPTED,
        () -> connections.verify(connectionId));
  }

  @GetMapping("/connections/{connectionId}/plans")
  @Authz("listCollectionPlans")
  @Transactional(readOnly = true)
  public Plans listCollectionPlans(@PathVariable UUID connectionId) {
    return new Plans(connections.plans(connectionId));
  }

  /** One plan per assessment and capability: saving it again changes it. */
  @PutMapping("/connections/{connectionId}/plans")
  @Authz("saveCollectionPlan")
  @Transactional
  public PlanView saveCollectionPlan(@PathVariable UUID connectionId, @RequestBody JsonNode raw) {
    NewPlan body = bodies.bind(raw, NewPlan.class);
    return connections.savePlan(
        connectionId,
        body.assessmentId(),
        body.capability(),
        body.requirementIds(),
        body.schedule());
  }

  @DeleteMapping("/connections/{connectionId}/plans/{planId}")
  @Authz("deleteCollectionPlan")
  @Transactional
  public ResponseEntity<Void> deleteCollectionPlan(
      @PathVariable UUID connectionId, @PathVariable UUID planId) {
    connections.endPlan(connectionId, planId);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/connections/{connectionId}/plans/{planId}/jobs")
  @Authz("startCollection")
  @Transactional
  public ResponseEntity<Object> startCollection(
      @PathVariable UUID connectionId,
      @PathVariable UUID planId,
      @RequestHeader("Idempotency-Key") UUID key) {
    return idempotency.execute(
        "startCollection:" + planId,
        key,
        "",
        HttpStatus.ACCEPTED,
        () -> connections.collect(connectionId, planId));
  }

  @GetMapping("/connections/{connectionId}/jobs")
  @Authz("listCollectionJobs")
  @Transactional(readOnly = true)
  public Page<JobView> listCollectionJobs(
      @PathVariable UUID connectionId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return connections.jobs(connectionId, limit, cursor);
  }
}
