package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.DraftService.DraftSummary;
import com.psc.core.evidence.internal.DraftService.DraftView;
import com.psc.core.evidence.internal.DraftService.NewDraft;
import com.psc.core.evidence.internal.DraftService.Outline;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

/** Drafts of documents (FR-EVP-05). */
@RestController
@RequestMapping("/api/v1")
class DraftController {

  private static final String KINDS = "policy|procedure|diagram|control_description|questionnaire";

  /** Body of createDraft. */
  record Request(
      @NotNull @Pattern(regexp = KINDS) String kind,
      @NotBlank @Size(max = 200) @Pattern(regexp = "^[^\\p{Cntrl}]+$") String title,
      @NotBlank @Size(max = 50000) @Pattern(regexp = "^[\\P{Cntrl}\\n\\r\\t]+$") String content,
      @Size(max = 50)
          List<@NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String>
              requirementIds,
      UUID replaces) {}

  private final DraftService drafts;
  private final Idempotency idempotency;
  private final Bodies bodies;

  DraftController(DraftService drafts, Idempotency idempotency, Bodies bodies) {
    this.drafts = drafts;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/drafts")
  @Authz("listDrafts")
  @Transactional(readOnly = true)
  public Page<DraftSummary> listDrafts(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return drafts.list(assessmentId, limit, cursor);
  }

  @PostMapping("/assessments/{assessmentId}/drafts")
  @Authz("createDraft")
  @Transactional
  public ResponseEntity<Object> createDraft(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    Request body = bodies.bind(raw, Request.class);
    drafts.requireVisible(assessmentId);
    NewDraft draft =
        new NewDraft(
            body.kind(),
            body.title(),
            body.content(),
            body.requirementIds() == null
                ? List.of()
                : body.requirementIds().stream().distinct().toList(),
            body.replaces());
    return idempotency.execute(
        "createDraft:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> drafts.create(assessmentId, draft));
  }

  @GetMapping("/assessments/{assessmentId}/draft-outline")
  @Authz("getDraftOutline")
  @Transactional(readOnly = true)
  public Outline getDraftOutline(
      @PathVariable UUID assessmentId,
      @RequestParam @Pattern(regexp = "^(" + KINDS + ")$") String kind) {
    return drafts.outline(assessmentId, kind);
  }

  @GetMapping("/drafts/{draftId}")
  @Authz("getDraft")
  @Transactional(readOnly = true)
  public DraftView getDraft(@PathVariable UUID draftId) {
    return drafts.view(draftId);
  }

  @GetMapping("/drafts/{draftId}/file")
  @Authz("getDraftFile")
  @Transactional
  public ResponseEntity<byte[]> getDraftFile(@PathVariable UUID draftId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename("draft-" + draftId + ".md").build().toString())
        .header("X-Content-Type-Options", "nosniff")
        .body(drafts.file(draftId));
  }
}
