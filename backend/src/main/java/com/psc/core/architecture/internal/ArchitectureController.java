package com.psc.core.architecture.internal;

import com.psc.core.architecture.internal.ArchitectureService.Summary;
import com.psc.core.architecture.internal.ArchitectureService.View;
import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.TrustBoundary;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The model of an environment and its versions (FR-ARCH-01 to 03, 05, 06). */
@RestController
@RequestMapping("/api/v1")
class ArchitectureController {

  /** A component; who says so is never taken from the request. */
  record NewElement(
      @NotNull String elementId,
      @NotNull String type,
      @NotNull String name,
      String componentVersion) {}

  /** A relation between two components. */
  record NewRelationship(
      @NotNull String relationshipId,
      @NotNull String from,
      @NotNull String to,
      @NotNull String type) {}

  /** A data flow. */
  record NewFlow(
      @NotNull String flowId,
      @NotNull String kind,
      @NotNull List<@NotNull String> dataTypes,
      @NotNull List<@NotNull String> path) {}

  /** A trust boundary. */
  record NewBoundary(
      @NotNull String boundaryId, @NotNull String name, @NotNull List<@NotNull String> members) {}

  /** Body of createArchitectureVersion: the whole model. */
  record NewVersion(
      UUID basedOn,
      @NotNull List<@NotNull @Valid NewElement> elements,
      @NotNull List<@NotNull @Valid NewRelationship> relationships,
      @NotNull List<@NotNull @Valid NewFlow> dataFlows,
      @NotNull List<@NotNull @Valid NewBoundary> trustBoundaries) {

    Model model() {
      return new Model(
          elements.stream()
              .map(e ->
                  new Element(e.elementId(), e.type(), e.name(), e.componentVersion(), List.of()))
              .toList(),
          relationships.stream()
              .map(r -> new Relationship(r.relationshipId(), r.from(), r.to(), r.type(), List.of()))
              .toList(),
          dataFlows.stream()
              .map(f ->
                  new DataFlow(f.flowId(), f.kind(), sorted(f.dataTypes()), f.path(), List.of()))
              .toList(),
          trustBoundaries.stream()
              .map(b -> new TrustBoundary(b.boundaryId(), b.name(), sorted(b.members()), List.of()))
              .toList());
    }
  }

  /** Their order means nothing, so it is no change either. */
  private static List<String> sorted(List<String> values) {
    return values.stream().sorted().toList();
  }

  /** Body of confirmProfile. */
  record Decision(
      @NotNull @Pattern(regexp = "confirm|reject") String decision,
      @Size(min = 1, max = 8000) String corrections) {}

  private final ArchitectureService architecture;
  private final Idempotency idempotency;
  private final Bodies bodies;

  ArchitectureController(ArchitectureService architecture, Idempotency idempotency, Bodies bodies) {
    this.architecture = architecture;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/environments/{environmentId}/architecture-versions")
  @Authz("listArchitectureVersions")
  @Transactional(readOnly = true)
  public ResponseEntity<List<Summary>> listArchitectureVersions(@PathVariable UUID environmentId) {
    return fresh(architecture.list(environmentId));
  }

  @PostMapping("/environments/{environmentId}/architecture-versions")
  @Authz("createArchitectureVersion")
  @Transactional
  public ResponseEntity<Object> createArchitectureVersion(
      @PathVariable UUID environmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewVersion body = bodies.bind(raw, NewVersion.class);
    architecture.requireEnvironment(environmentId);
    return idempotency.execute(
        "createArchitectureVersion:" + environmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> architecture.create(environmentId, body.basedOn(), body.model()));
  }

  @GetMapping("/architecture-versions/{architectureVersionId}")
  @Authz("getArchitectureVersion")
  @Transactional(readOnly = true)
  public ResponseEntity<View> getArchitectureVersion(@PathVariable UUID architectureVersionId) {
    return fresh(architecture.get(architectureVersionId));
  }

  @PostMapping("/architecture-versions/{architectureVersionId}/confirmation")
  @Authz("confirmProfile")
  @Transactional
  public ResponseEntity<Object> confirmProfile(
      @PathVariable UUID architectureVersionId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Decision body = bodies.bind(raw, Decision.class);
    architecture.visible(architectureVersionId);
    return idempotency.execute(
        "confirmProfile:" + architectureVersionId,
        key,
        raw,
        HttpStatus.OK,
        () ->
            architecture.decide(
                architectureVersionId, body.decision(), body.corrections(), ifMatch));
  }

  @GetMapping("/architecture-versions/{architectureVersionId}/diff")
  @Authz("diffArchitectureVersions")
  @Transactional(readOnly = true)
  public ResponseEntity<ModelDiff> diffArchitectureVersions(
      @PathVariable UUID architectureVersionId, @RequestParam UUID against) {
    return fresh(architecture.diff(architectureVersionId, against));
  }

  private static <T> ResponseEntity<T> fresh(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
