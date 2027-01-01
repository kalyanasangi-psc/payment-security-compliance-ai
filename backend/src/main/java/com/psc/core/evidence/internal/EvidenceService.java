package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.evidence.UploadTarget;
import com.psc.core.evidence.UploadTarget.PresignedUpload;
import com.psc.core.evidence.internal.persistence.DraftStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.CurrentVersion;
import com.psc.core.evidence.internal.persistence.EvidenceStore.ListedUpload;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Mapping;
import com.psc.core.evidence.internal.persistence.EvidenceStore.NewUpload;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Upload;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Upload creation and evidence reads for the API, in the signed-in user's tenant and scope. */
@Service
class EvidenceService {

  /** Presigned POST lifetime. */
  static final Duration UPLOAD_TTL = Duration.ofMinutes(15);

  /** Uploads of one person for which a file may still arrive. */
  private static final int MAX_AWAITED = 20;

  private final EvidenceStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final CoreTransitions transitions;
  private final UploadTarget target;
  private final EvidenceRequestService requests;
  private final SharedEvidenceStore shared;
  private final DraftStore drafts;
  private final Quotas quotas;
  private final AuditLog audit;
  private final JsonMapper json;

  EvidenceService(
      EvidenceStore store,
      VersionLookup versions,
      PackCatalogue catalogue,
      CoreTransitions transitions,
      UploadTarget target,
      EvidenceRequestService requests,
      SharedEvidenceStore shared,
      DraftStore drafts,
      Quotas quotas,
      AuditLog audit,
      JsonMapper json) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
    this.transitions = transitions;
    this.target = target;
    this.requests = requests;
    this.shared = shared;
    this.drafts = drafts;
    this.quotas = quotas;
    this.audit = audit;
    this.json = json;
  }

  /**
   * Creates the upload record that pins tenant, assessment and version (ADR-0010 rev 3). Returns
   * only the upload id, which is all the idempotency record keeps; the presigned POST is made by
   * {@link #presigned(UUID)} on every call (review 1.5b M4).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> createUpload(
      UUID assessmentId,
      List<String> requirementIds,
      String fileName,
      String contentType,
      long sizeBytes,
      UUID evidenceRequestId,
      UUID replacesEvidenceId,
      String sha256,
      boolean despiteKnownFile) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    VersionContext version = visible(versions.current(assessmentId).orElse(null));
    if (version.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    if (replacesEvidenceId != null) {
      requireReplaceable(replacesEvidenceId, version, context, me);
    }
    List<String> requirements = covering(requirementIds, replacesEvidenceId, version);
    List<Map<String, String>> unknown = new ArrayList<>();
    for (String requirementId : requirements) {
      if (!assessed(version, requirementId)) {
        unknown.add(
            Map.of(
                "code",
                "UNKNOWN_REQUIREMENT",
                "message",
                "Requirement "
                    + DlpRuleset.packaged().storable(requirementId)
                    + " is not assessed in this assessment version"));
      }
    }
    if (!unknown.isEmpty()) {
      throw ApiException.rejected("Unknown requirements", unknown);
    }
    if (evidenceRequestId != null) {
      requests.requireUsableFor(evidenceRequestId, version, requirements);
    }
    // Only whoever may read these drafts is told so at once. Every other file of a draft is refused
    // when it is here (IntakeSteps), so that nobody finds out by a checksum which drafts there are.
    if (sha256 != null
        && context.hasAnyRole(READS_DRAFTS)
        && !context.limitedToAssessments()
        && drafts.isFileOfDraft(sha256, assessmentId)) {
      throw ApiException.conflict(
          "IS_A_DRAFT", "This file is a draft that was prepared here; a draft is no evidence");
    }
    if (sha256 != null && !despiteKnownFile) {
      requireUnknown(assessmentId, sha256, onlyContributes(context) ? me : null);
    }
    quotas.require(Quota.STORAGE, sizeBytes);
    // Counted behind the quota's lock: nobody reserves the company's storage without sending files.
    if (store.awaited(me) >= MAX_AWAITED) {
      throw new ApiException(
              HttpStatus.TOO_MANY_REQUESTS,
              "TOO_MANY_UPLOADS",
              "Too many files were announced and not sent. Try again in half an hour")
          .withProperty("retryAfterSeconds", 1800L);
    }
    UUID uploadId = UUID.randomUUID();
    String objectKey = context.tenantId() + "/" + uploadId + "/" + UUID.randomUUID();
    store.insertUpload(
        new NewUpload(
            uploadId,
            assessmentId,
            version.versionId(),
            requirements,
            me,
            displayName(fileName),
            contentType,
            sizeBytes,
            objectKey,
            evidenceRequestId,
            null,
            null,
            replacesEvidenceId));
    Map<String, String> details = new LinkedHashMap<>();
    details.put("assessmentId", assessmentId.toString());
    details.put("versionId", version.versionId().toString());
    details.put("requirements", String.valueOf(requirements.size()));
    if (evidenceRequestId != null) {
      details.put("evidenceRequestId", evidenceRequestId.toString());
    }
    if (replacesEvidenceId != null) {
      details.put("replacesEvidenceId", replacesEvidenceId.toString());
    }
    audit.record(
        "createUpload", AuditOutcome.SUCCESS, "evidence_upload", uploadId.toString(), details);
    return Map.of("uploadId", uploadId.toString());
  }

  boolean assessed(VersionContext version, String requirementId) {
    // requirementExists re-verifies the pinned pack version (ADR-0033 amendment 2).
    return catalogue.requirementExists(version.packVersionId(), requirementId)
        && transitions.tracks(version.versionId(), requirementId);
  }

  /** A newer version belongs at least to every requirement the present one belongs to. */
  List<String> covering(List<String> requirementIds, UUID replaces, VersionContext version) {
    Set<String> all = new java.util.LinkedHashSet<>(requirementIds);
    if (replaces != null) {
      store.replaceable(replaces).orElseThrow(ApiException::notFound).requirementIds().stream()
          .filter(id -> assessed(version, id))
          .forEach(all::add);
    }
    return List.copyOf(all);
  }

  private void requireReplaceable(
      UUID evidenceId, VersionContext version, TenantContext context, UUID me) {
    EvidenceStore.Replaceable current =
        store
            .replaceable(evidenceId)
            .filter(r -> r.assessmentId().equals(version.assessmentId()))
            .filter(r -> !onlyContributes(context) || store.contributed(evidenceId, me))
            .orElseThrow(ApiException::notFound);
    if (!current.assessmentVersionId().equals(version.versionId())) {
      throw ApiException.conflict(
          "EVIDENCE_OF_EARLIER_VERSION",
          "This evidence belongs to an earlier version of the assessment; upload the file as new");
    }
    // Its next version would be trusted less, and the next collection would replace that one again.
    if ("automatic".equals(current.collectionMethod())) {
      throw ApiException.conflict(
          "EVIDENCE_IS_COLLECTED",
          "This evidence is collected; start the collection again instead");
    }
  }

  /** The upload id of a stored or fresh createUpload result. */
  UUID uploadIdOf(Object stored) {
    JsonNode node = json.valueToTree(stored);
    return UUID.fromString(node.path("uploadId").asString());
  }

  /**
   * A fresh presigned POST for an upload still awaiting its object; once the object has arrived (or
   * the upload ended, or is a quarter of an hour old) a replayed create is a conflict, never a
   * second upload slot.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> presigned(UUID uploadId) {
    Upload upload = store.findUpload(uploadId).orElseThrow(ApiException::notFound);
    visible(versions.byId(upload.versionId()).orElse(null));
    if (!"created".equals(upload.stage()) || !store.mayReceiveFile(uploadId)) {
      throw ApiException.conflict(
          "UPLOAD_NOT_AWAITING", "The upload is no longer awaiting its file");
    }
    PresignedUpload presigned =
        target.presign(upload.objectKey(), upload.contentType(), upload.sizeBytes(), UPLOAD_TTL);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("uploadId", upload.id().toString());
    body.put("url", presigned.url());
    body.put("fields", presigned.fields());
    body.put("expiresAt", presigned.expiresAt().toString());
    return body;
  }

  /** One upload in the list of an assessment. */
  record UploadView(
      UUID uploadId,
      String fileName,
      String contentType,
      long sizeBytes,
      List<String> requirementIds,
      String stage,
      String reason,
      UUID evidenceId,
      UUID uploadedBy,
      boolean uploadedByMe,
      String createdAt,
      boolean collected,
      Integer evidenceVersion,
      boolean replaced) {

    UploadView {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /**
   * Uploads of an assessment, newest first. Who is only an evidence contributor sees their own in
   * this list; reading one upload or record by its id keeps the rules of those calls.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Page<UploadView> uploads(UUID assessmentId, Integer limit, String cursor) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    UUID onlyBy = onlyContributes(context) ? me : null;
    List<ListedUpload> rows =
        store.uploads(
            assessmentId,
            onlyBy,
            before == null ? null : before.time(),
            before == null ? null : before.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      ListedUpload last = rows.get(size - 1);
      next = Cursors.encode(last.createdAt(), last.id());
    }
    return new Page<>(
        rows.stream()
            .map(u ->
                new UploadView(
                    u.id(),
                    u.fileName(),
                    u.contentType(),
                    u.sizeBytes(),
                    u.requirementIds(),
                    apiStage(u.stage()),
                    u.reason(),
                    u.evidenceId(),
                    u.uploadedBy(),
                    u.uploadedBy().equals(me),
                    u.createdAt().toInstant().toString(),
                    u.collected(),
                    u.evidenceVersion(),
                    u.replaced()))
            .toList(),
        next);
  }

  /** One version in the history of a piece of evidence. */
  record VersionView(
      int evidenceVersion,
      boolean current,
      String fileName,
      String sourceSystem,
      String collectionMethod,
      String trustLevel,
      boolean contributedByMe,
      String acceptedAt) {}

  record History(List<VersionView> items) {

    History {
      items = List.copyOf(items);
    }
  }

  /** Where every version of a piece of evidence came from, newest first; without its content. */
  @Transactional(propagation = Propagation.MANDATORY)
  History history(UUID evidenceId) {
    CurrentVersion current = store.current(evidenceId).orElseThrow(ApiException::notFound);
    visible(versions.current(current.assessmentId()).orElse(null));
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    return new History(
        store.history(evidenceId).stream()
            .map(v ->
                new VersionView(
                    v.versionNo(),
                    v.current(),
                    v.fileName(),
                    v.sourceSystem(),
                    v.collectionMethod(),
                    v.trustLevel(),
                    v.uploadedBy().equals(me),
                    v.createdAt().toInstant().toString()))
            .toList());
  }

  /**
   * The same file again: the evidence there is can be used instead. The fingerprint is what the
   * browser says, so it is a hint only; who only contributes hears of their own files alone.
   */
  private void requireUnknown(UUID assessmentId, String sha256, UUID onlyBy) {
    shared
        .known(assessmentId, sha256, onlyBy)
        .ifPresent(known -> {
          throw ApiException.conflict(
                  "EVIDENCE_KNOWN", "This file is accepted as evidence for this product already")
              .withProperty("evidenceId", known.evidenceId().toString())
              .withProperty("evidenceVersion", known.versionNo())
              .withProperty("assessmentId", known.assessmentId().toString());
        });
  }

  /** As {@code listDrafts}. */
  private static final Set<Role> READS_DRAFTS =
      Set.of(
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR);

  /** Whether the member has no other role than evidence contributor. */
  static boolean onlyContributes(TenantContext context) {
    return context.roles().equals(Set.of(Role.EVIDENCE_CONTRIBUTOR));
  }

  /** Pipeline status with the internal stages mapped to the API's names. */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> uploadStatus(UUID uploadId) {
    Upload upload = store.findUpload(uploadId).orElseThrow(ApiException::notFound);
    visible(versions.byId(upload.versionId()).orElse(null));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("uploadId", upload.id().toString());
    body.put("stage", apiStage(upload.stage()));
    body.put("evidenceId", upload.evidenceId() == null ? null : upload.evidenceId().toString());
    body.put("rejectionReason", upload.rejectionReason());
    return body;
  }

  /** The current evidence version with provenance ({@code evidence-record.schema.json}). */
  @Transactional(propagation = Propagation.MANDATORY)
  JsonNode record(UUID evidenceId) {
    CurrentVersion current = store.current(evidenceId).orElseThrow(ApiException::notFound);
    visible(versions.current(current.assessmentId()).orElse(null));
    ObjectNode body = json.createObjectNode();
    body.put("schemaVersion", "1.0");
    body.put("evidenceId", current.evidenceId().toString());
    body.put("evidenceVersion", current.versionNo());
    body.put("tenantId", TenantContextHolder.require().tenantId().toString());
    body.put("createdAt", current.createdAt().toInstant().toString());
    JsonNode provenance = json.readTree(current.provenanceJson());
    provenance.properties().forEach(e -> body.set(e.getKey(), e.getValue()));
    ObjectNode mappings = body.putObject("mappings");
    ArrayNode requirements = mappings.putArray("requirements");
    Map<UUID, String> packIds = new HashMap<>();
    for (Mapping m : store.mappings(current.versionId())) {
      // Only of its own assessment: where else it was accepted is told there.
      if (versions
          .byId(m.versionId())
          .filter(v -> v.assessmentId().equals(current.assessmentId()))
          .isEmpty()) {
        continue;
      }
      String packId = packIds.computeIfAbsent(m.versionId(), this::packId);
      ObjectNode item = requirements.addObject();
      item.put("packId", packId);
      item.put("requirementId", m.requirementId());
    }
    mappings.putArray("findings");
    return body;
  }

  static String apiStage(String stage) {
    return switch (stage) {
      case "created" -> "awaiting_upload";
      case "received" -> "scanning";
      case "scanned" -> "parsing";
      case "parsed" -> "dlp";
      case "accepted", "rejected", "failed" -> stage;
      default -> throw new IllegalStateException("unknown upload stage");
    };
  }

  /**
   * The display name stored before any content check: all DLP rules applied (a name may itself
   * carry a PAN or token; DLP before persistence), bounded to the column length.
   */
  static String displayName(String fileName) {
    String scrubbed = DlpRuleset.packaged().storable(fileName);
    return scrubbed.length() > 255 ? scrubbed.substring(0, 255) : scrubbed;
  }

  /** Pack identity only (no content), so a record stays readable whatever the pack's state. */
  private String packId(UUID assessmentVersionId) {
    VersionContext version = versions.byId(assessmentVersionId).orElseThrow(ApiException::notFound);
    return catalogue
        .pinned(version.packVersionId())
        .orElseThrow(ApiException::notFound)
        .version()
        .packId();
  }

  /** Outside the caller's product scope or absent: 404. */
  static VersionContext visible(VersionContext version) {
    if (version == null
        || !TenantContextHolder.require().canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    return version;
  }
}
