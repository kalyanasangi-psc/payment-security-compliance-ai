package com.psc.core.transition.internal;

import com.psc.core.identityaccess.StepUp;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Reasons;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.guard.Source;
import com.psc.core.transition.internal.persistence.StatusStore;
import com.psc.core.transition.internal.persistence.StatusStore.StatusRow;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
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

/** Requirement statuses: list, human proposals and per-requirement acceptance (LLD section 3). */
@RestController
@RequestMapping("/api/v1/assessments/{assessmentId}/requirements")
class TransitionController {

  /** Body of proposeRequirementStatus ({@code StatusProposal}). */
  record StatusProposal(
      @NotNull @Pattern(regexp = "applicability|evidenceValidation|finding|remediation")
          String dimension,
      @NotBlank @Size(max = 64) String proposedValue,
      @NotNull @Size(max = 4000) String rationale,
      @Size(max = 100) List<UUID> evidenceIds) {}

  /** Body of acceptRequirementConclusion. */
  record Acceptance(
      @NotNull @Pattern(regexp = "accept|reject") String decision,
      @Size(max = 4000) String comment) {}

  /** Page of requirement statuses. */
  record StatusPage(List<Map<String, Object>> items, String nextCursor) {}

  private static final java.util.regex.Pattern ETAG =
      java.util.regex.Pattern.compile("^\"rs-(\\d{1,9})-(\\d{1,18})\"$");
  private static final java.util.regex.Pattern REQUIREMENT_ID =
      java.util.regex.Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");

  private final TransitionService transitions;
  private final StatusStore store;
  private final VersionLookup versions;
  private final Idempotency idempotency;
  private final Bodies bodies;
  private final StepUp stepUp;
  private final PackCatalogue catalogue;
  private final RequirementDetails details;

  TransitionController(
      TransitionService transitions,
      StatusStore store,
      VersionLookup versions,
      Idempotency idempotency,
      Bodies bodies,
      StepUp stepUp,
      PackCatalogue catalogue,
      RequirementDetails details) {
    this.transitions = transitions;
    this.store = store;
    this.versions = versions;
    this.idempotency = idempotency;
    this.bodies = bodies;
    this.stepUp = stepUp;
    this.catalogue = catalogue;
    this.details = details;
  }

  @GetMapping
  @Authz("listRequirementStatuses")
  @Transactional(readOnly = true)
  public StatusPage listRequirementStatuses(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    VersionContext version = visible(assessmentId);
    int size = Cursors.limit(limit);
    Integer afterOrdinal = null;
    String afterId = null;
    String decoded = Cursors.decode(cursor).orElse(null);
    if (decoded != null) {
      String[] parts = decoded.split("\\|", 2);
      if (parts.length != 2 || !parts[0].matches("\\d{1,9}")) {
        throw ApiException.badRequest("INVALID_CURSOR", "The cursor is not valid");
      }
      afterOrdinal = Integer.parseInt(parts[0]);
      afterId = parts[1];
    }
    List<StatusRow> rows = store.page(version.versionId(), afterOrdinal, afterId, size + 1);
    String next = null;
    if (rows.size() > size) {
      StatusRow last = rows.get(size - 1);
      next = Cursors.encode(last.ordinal() + "|" + last.status().requirementId());
      rows = rows.subList(0, size);
    }
    Map<String, String> titles = catalogue.titles(version.packVersionId());
    return new StatusPage(
        rows.stream()
            .map(r -> {
              Map<String, Object> item = view(r, version.versionNo());
              String title = titles.get(r.status().requirementId());
              if (title != null) {
                item.put("title", title);
              }
              return item;
            })
            .toList(),
        next);
  }

  @GetMapping("/{requirementId}")
  @Authz("getRequirement")
  @Transactional(readOnly = true)
  public RequirementDetails.View getRequirement(
      @PathVariable UUID assessmentId, @PathVariable String requirementId) {
    requireRequirementId(requirementId);
    return details.view(visible(assessmentId), requirementId);
  }

  @PostMapping("/{requirementId}/proposals")
  @Authz("proposeRequirementStatus")
  @Transactional
  public ResponseEntity<Object> proposeRequirementStatus(
      @PathVariable UUID assessmentId,
      @PathVariable String requirementId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    StatusProposal body = bodies.bind(raw, StatusProposal.class);
    requireRequirementId(requirementId);
    VersionContext version = visible(assessmentId);
    Reasons.require(body.rationale());
    long expected = rowVersion(ifMatch, version);
    Dimension dimension =
        Dimension.byApiName(body.dimension())
            .filter(Dimension::proposable)
            .orElseThrow(() -> ApiException.badRequest("INVALID_REQUEST", "Unknown dimension"));
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    return idempotency.execute(
        "proposeRequirementStatus:" + assessmentId + ":" + requirementId,
        key,
        raw,
        HttpStatus.OK,
        () ->
            verdict(
                version.versionNo(),
                transitions.propose(
                    "proposeRequirementStatus",
                    version,
                    requirementId,
                    new Proposal(
                        dimension,
                        body.proposedValue(),
                        body.rationale(),
                        body.evidenceIds() == null ? List.of() : body.evidenceIds(),
                        Source.HUMAN,
                        me,
                        List.of(),
                        false),
                    expected,
                    null)));
  }

  @PostMapping("/{requirementId}/acceptance")
  @Authz("acceptRequirementConclusion")
  @Transactional
  public ResponseEntity<Object> acceptRequirementConclusion(
      @PathVariable UUID assessmentId,
      @PathVariable String requirementId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Acceptance body = bodies.bind(raw, Acceptance.class);
    requireRequirementId(requirementId);
    VersionContext version = visible(assessmentId);
    boolean accept = "accept".equals(body.decision());
    if (!accept) {
      Reasons.require(body.comment()); // before the passkey approval is used up (FR-REV-04)
    }
    long expected = rowVersion(ifMatch, version);
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    return idempotency.execute(
        "acceptRequirementConclusion:" + assessmentId + ":" + requirementId,
        key,
        raw,
        HttpStatus.OK,
        () -> {
          Map<String, String> evidence =
              stepUp.verify(
                  "acceptRequirementConclusion",
                  "requirement_status",
                  assessmentId + ":" + requirementId,
                  bound(ifMatch, raw),
                  assertion);
          return verdict(
              version.versionNo(),
              transitions.accept(
                  version, requirementId, accept, body.comment(), expected, me, evidence));
        });
  }

  private VersionContext visible(UUID assessmentId) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    if (!TenantContextHolder.require().canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    return version;
  }

  private static void requireRequirementId(String requirementId) {
    if (!REQUIREMENT_ID.matcher(requirementId).matches()) {
      throw ApiException.notFound();
    }
  }

  /**
   * Row version from an If-Match bound to the assessment version (review L1): an ETag of another
   * version of the same assessment never matches.
   */
  private static long rowVersion(String ifMatch, VersionContext version) {
    java.util.regex.Matcher m = ifMatch == null ? null : ETAG.matcher(ifMatch);
    if (m == null || !m.matches() || Integer.parseInt(m.group(1)) != version.versionNo()) {
      throw TransitionService.preconditionFailed();
    }
    return Long.parseLong(m.group(2));
  }

  static String etag(int versionNo, long rowVersion) {
    return "\"rs-" + versionNo + "-" + rowVersion + "\"";
  }

  /** Step-up covers the request and the state it applies to (If-Match), review L2. */
  static Map<String, Object> bound(String ifMatch, JsonNode raw) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("ifMatch", ifMatch);
    body.put("request", raw);
    return body;
  }

  private static Map<String, Object> verdict(int versionNo, TransitionService.Outcome outcome) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("verdict", outcome.verdict());
    body.put("resultingValue", outcome.resultingValue());
    body.put("reviewId", outcome.reviewId());
    body.put("violations", outcome.violations());
    body.put("etag", etag(versionNo, outcome.rowVersion()));
    return body;
  }

  static Map<String, Object> view(StatusRow row, int versionNo) {
    var s = row.status();
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("requirementId", s.requirementId());
    item.put("packId", row.packId());
    item.put("critical", s.critical());
    item.put("applicability", s.applicability());
    item.put("evidenceCollection", s.evidenceCollection());
    item.put("evidenceValidation", s.evidenceValidation());
    item.put("testing", s.testing());
    item.put("finding", s.finding());
    item.put("remediation", s.remediation());
    item.put("approval", s.approval());
    if (row.acceptedBy() != null) {
      item.put(
          "humanAcceptance",
          Map.of(
              "acceptedBy", row.acceptedBy().toString(),
              "acceptedAt", row.acceptedAt().toInstant().toString()));
    }
    if (row.verificationId() != null) {
      item.put("verificationId", row.verificationId().toString());
    }
    item.put("etag", etag(versionNo, s.rowVersion()));
    return item;
  }
}
