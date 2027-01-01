package com.psc.core.evidence.internal;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import com.psc.core.shared.web.StoredText;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import tools.jackson.databind.node.ObjectNode;

/** Evidence uploads and records (ADR-0010 rev 3 and amendment 2). */
@RestController
@RequestMapping("/api/v1")
class EvidenceController {

  /** Maximum upload size (200 MiB, OpenAPI {@code sizeBytes.maximum}). */
  static final long MAX_BYTES = 209_715_200L;

  /** Body of createUpload. */
  record NewUpload(
      @NotNull UUID assessmentId,
      @NotNull @Size(min = 1, max = 50)
          List<@NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String>
              requirementIds,
      @NotBlank @Size(max = 255) @Pattern(regexp = "^[^\\p{Cntrl}/\\\\]+$") String fileName,
      @NotBlank
          @Size(max = 100)
          @Pattern(
              regexp =
                  "^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,63}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,63}$")
          String contentType,
      @NotNull @Min(1) @Max(MAX_BYTES) Long sizeBytes,
      UUID evidenceRequestId,
      UUID replacesEvidenceId,
      @Pattern(regexp = "^[a-f0-9]{64}$") String sha256,
      Boolean despiteKnownFile) {}

  private final EvidenceService evidence;
  private final Idempotency idempotency;
  private final Bodies bodies;

  EvidenceController(EvidenceService evidence, Idempotency idempotency, Bodies bodies) {
    this.evidence = evidence;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @PostMapping("/evidence/uploads")
  @Authz("createUpload")
  @Transactional
  public ResponseEntity<Object> createUpload(
      @RequestHeader("Idempotency-Key") UUID key, @RequestBody JsonNode raw) {
    NewUpload body = bodies.bind(raw, NewUpload.class);
    StoredText.require(body.contentType());
    // The key remembers a checksum of the request: never one of a name with card data in it.
    JsonNode kept =
        ((ObjectNode) raw.deepCopy()).put("fileName", EvidenceService.displayName(body.fileName()));
    // The idempotency record keeps only the upload id; the presigned POST is never stored.
    ResponseEntity<Object> stored =
        idempotency.execute(
            "createUpload",
            key,
            kept,
            HttpStatus.CREATED,
            () ->
                evidence.createUpload(
                    body.assessmentId(),
                    body.requirementIds(),
                    body.fileName(),
                    body.contentType(),
                    body.sizeBytes(),
                    body.evidenceRequestId(),
                    body.replacesEvidenceId(),
                    body.sha256(),
                    Boolean.TRUE.equals(body.despiteKnownFile())));
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(evidence.presigned(evidence.uploadIdOf(stored.getBody())));
  }

  @GetMapping("/assessments/{assessmentId}/evidence-uploads")
  @Authz("listUploads")
  @Transactional(readOnly = true)
  public Page<EvidenceService.UploadView> listUploads(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return evidence.uploads(assessmentId, limit, cursor);
  }

  @GetMapping("/evidence/uploads/{uploadId}")
  @Authz("getUploadStatus")
  @Transactional(readOnly = true)
  public Map<String, Object> getUploadStatus(@PathVariable UUID uploadId) {
    return evidence.uploadStatus(uploadId);
  }

  @GetMapping("/evidence/records/{evidenceId}")
  @Authz("getEvidenceRecord")
  @Transactional(readOnly = true)
  public JsonNode getEvidenceRecord(@PathVariable UUID evidenceId) {
    return evidence.record(evidenceId);
  }

  @GetMapping("/evidence/records/{evidenceId}/versions")
  @Authz("listEvidenceVersions")
  @Transactional(readOnly = true)
  public EvidenceService.History listEvidenceVersions(@PathVariable UUID evidenceId) {
    return evidence.history(evidenceId);
  }
}
