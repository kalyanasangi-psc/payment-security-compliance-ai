package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.CollectionOrigins;
import com.psc.core.evidence.EvidenceIntake.Cleaned;
import com.psc.core.evidence.EvidenceIntake.DlpOutcome;
import com.psc.core.evidence.EvidenceIntake.Refused;
import com.psc.core.evidence.EvidenceIntake.RejectionStage;
import com.psc.core.evidence.EvidenceIntake.Result;
import com.psc.core.evidence.EvidenceIntake.Transformation;
import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.evidence.TestOrigins;
import com.psc.core.evidence.internal.persistence.DraftStore;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.NewVersion;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Upload;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One transaction per pipeline call, in the upload's tenant (bound by the caller). The upload row
 * is locked first; the call is checked against the recorded stage (one-time, forward only), and the
 * database trigger enforces the same edges independently.
 */
@Component
class IntakeSteps {

  static final String RECEIVED = "evidenceUploadReceived";
  static final String SCANNED = "evidenceUploadScanned";
  static final String PARSED = "evidenceUploadParsed";
  static final String ACCEPTED = "evidenceAccepted";
  static final String REJECTED = "evidenceUploadRejected";
  static final String FAILED = "evidenceUploadFailed";

  static final String COLLECTOR_IDENTITY = "psc-core-upload-intake";
  static final String COLLECTOR_VERSION = "1.0.0";
  static final String SOURCE_SYSTEM = "psc-portal-upload";

  /**
   * The file is a draft that was prepared here (FR-EVP-05). Core rejects the very file; the DLP
   * stage rejects a changed one that still holds the label, with the same reason.
   */
  static final String IS_A_DRAFT = "is_a_draft";

  /** The stages before an outcome, in order. */
  private static final List<String> ORDER = List.of("created", "received", "scanned", "parsed");

  private static final Set<String> TERMINAL = Set.of("accepted", "rejected", "failed");
  private static final Pattern SHA256 = Pattern.compile("^[a-f0-9]{64}$");
  private static final Pattern REASON = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
  private static final Pattern TOOL_VERSION =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+:-]{0,63}$");
  private static final Pattern CATEGORY = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
  private static final Pattern KEY_LEAF = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
  private static final Set<String> CLASSIFICATIONS =
      Set.of("public", "internal", "confidential", "restricted");
  private static final Set<String> STEPS =
      Set.of("parse", "ocr", "redact", "normalize", "chunk", "embed");

  private final EvidenceStore store;
  private final EvidenceRequestStore requests;
  private final VersionLookup versions;
  private final CoreTransitions transitions;
  private final Outbox outbox;
  private final AuditLog audit;
  private final CollectionOrigins origins;
  private final TestOrigins tests;
  private final SharedEvidenceService shared;
  private final DraftStore drafts;
  private final JsonMapper json;

  IntakeSteps(
      EvidenceStore store,
      EvidenceRequestStore requests,
      VersionLookup versions,
      CoreTransitions transitions,
      Outbox outbox,
      AuditLog audit,
      CollectionOrigins origins,
      TestOrigins tests,
      SharedEvidenceService shared,
      DraftStore drafts,
      JsonMapper json) {
    this.store = store;
    this.requests = requests;
    this.versions = versions;
    this.transitions = transitions;
    this.outbox = outbox;
    this.audit = audit;
    this.origins = origins;
    this.tests = tests;
    this.shared = shared;
    this.drafts = drafts;
    this.json = json;
  }

  @Transactional
  public Result received(UUID uploadId, String sha256, long sizeBytes) {
    Upload u = lock(uploadId);
    require(sha256 != null && SHA256.matcher(sha256).matches(), "INVALID_INPUT");
    require(sizeBytes >= 1, "INVALID_INPUT");
    if (reached(u, "received")) {
      require(
          sha256.equals(u.receivedSha256())
              && Long.valueOf(sizeBytes).equals(u.receivedSizeBytes()),
          "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    requireStage(u, "created");
    // The presigned POST limits the size; anything larger is refused (ADR-0010 stage 1).
    require(sizeBytes <= u.sizeBytes(), "SIZE_EXCEEDS_DECLARED");
    store.markReceived(uploadId, sha256, sizeBytes);
    return applied(RECEIVED, uploadId, "received", Map.of());
  }

  @Transactional
  public Result scanned(UUID uploadId, String scannerVersion, Verdict verdict, String reason) {
    Upload u = lock(uploadId);
    require(verdict != null && validVersion(scannerVersion), "INVALID_INPUT");
    if (verdict == Verdict.CLEAN) {
      require(reason == null, "INVALID_INPUT");
      if (reached(u, "scanned")) {
        // Clean again, possibly with newer signatures: the same outcome. The first version stays.
        return unchanged(u);
      }
      if (scanRejected(u) && IS_A_DRAFT.equals(u.rejectionReason())) {
        return unchanged(u); // the same report again: it was Core that rejected the file
      }
      require(!scanRejected(u), "CONFLICTING_OUTCOME");
      requireStage(u, "received");
      if (drafts.isFileOfDraft(u.receivedSha256())) {
        // The hash of the bytes the scanner read, whatever was announced.
        store.markScanRejected(uploadId, scannerVersion, IS_A_DRAFT, u.receivedSha256());
        settled(u);
        return applied(
            SCANNED, uploadId, "rejected", Map.of("verdict", "clean", "reason", IS_A_DRAFT));
      }
      store.markScanned(uploadId, scannerVersion);
      return applied(SCANNED, uploadId, "scanned", Map.of("verdict", "clean"));
    }
    require(validReason(reason), "INVALID_INPUT");
    if (scanRejected(u)) {
      require(
          scannerVersion.equals(u.scannerVersion()) && reason.equals(u.rejectionReason()),
          "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    requireStage(u, "received");
    store.markScanRejected(uploadId, scannerVersion, reason, u.receivedSha256());
    settled(u);
    return applied(SCANNED, uploadId, "rejected", Map.of("verdict", "rejected", "reason", reason));
  }

  @Transactional
  public Result parsed(
      UUID uploadId, String parserVersion, String intermediateSha256, String originalSha256) {
    Upload u = lock(uploadId);
    require(
        validVersion(parserVersion)
            && intermediateSha256 != null
            && SHA256.matcher(intermediateSha256).matches()
            && originalSha256 != null
            && SHA256.matcher(originalSha256).matches(),
        "INVALID_INPUT");
    if (reached(u, "parsed")) {
      require(
          parserVersion.equals(u.parserVersion())
              && intermediateSha256.equals(u.intermediateSha256())
              && originalSha256.equals(u.receivedSha256()),
          "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    requireStage(u, "scanned");
    // Binds the intermediate to the scanned original (ADR-0010 amendment 7): without it, forged
    // stage messages could pass off unscanned content under the scanned file's hash.
    requireScannedOriginal(u, originalSha256);
    store.markParsed(uploadId, parserVersion, intermediateSha256);
    return applied(PARSED, uploadId, "parsed", Map.of());
  }

  @Transactional
  public Result accepted(UUID uploadId, Cleaned cleaned) {
    Upload u = lock(uploadId);
    validate(u, cleaned);
    if ("accepted".equals(u.stage())) {
      // Same outcome only: the stored key and every derived provenance field (hashes,
      // classification, DLP outcome, rule-set version, redactions, categories, transformations)
      // must match what was recorded (review 1.5b L3, re-review item 5).
      EvidenceStore.StoredVersion stored =
          store.versionOfUpload(uploadId).orElseThrow(() -> new Refused("CONFLICTING_OUTCOME"));
      require(cleaned.rulesetVersion().equals(u.dlpRulesetVersion()), "CONFLICTING_OUTCOME");
      JsonNode recorded = json.readTree(stored.provenanceJson());
      JsonNode reported = provenance(u, cleaned);
      if (!stored.objectKey().equals(cleaned.objectKey())) {
        // A repeated DLP message stores the same content under another key (ADR-0010 amendment 9).
        // The code tells the stage that its own copy is not the recorded one.
        require(withoutTimes(recorded).equals(withoutTimes(reported)), "CONFLICTING_OUTCOME");
        throw new Refused("ALREADY_ACCEPTED");
      }
      require(recorded.equals(reported), "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    requireStage(u, "parsed");
    requireScannedOriginal(u, cleaned.originalSha256());
    // The DLP stage read the parser's output (security review Medium): input hash = intermediate.
    // An upload parsed before V12 has none and cannot be accepted (also refused by V12).
    require(u.intermediateSha256() != null, "INTERMEDIATE_HASH_MISSING");
    require(u.intermediateSha256().equals(cleaned.inputSha256()), "INPUT_HASH_MISMATCH");
    VersionContext version =
        versions.byId(u.versionId()).orElseThrow(() -> new Refused("NOT_FOUND"));
    if (versions.lockShared(version.versionId())) {
      throw new Refused("VERSION_IMMUTABLE");
    }
    if (u.testJobId() != null) {
      tests.beforeSettling(u.testJobId());
    }
    // Lock the requirement rows before the mappings reference them (their foreign keys take
    // key-share locks); sorted, so two uploads for the same requirements never deadlock.
    for (String requirementId : new java.util.TreeSet<>(u.requirementIds())) {
      transitions.lock(version, requirementId);
    }
    Origin origin = origin(u);
    // The database checks the same independently (V35).
    require(
        origin.resultSha256() == null || origin.resultSha256().equals(u.receivedSha256()),
        "ORIGIN_MISMATCH");
    boolean replaces = u.replacesEvidenceId() != null;
    UUID evidenceId = replaces ? u.replacesEvidenceId() : UUID.randomUUID();
    UUID versionRowId = UUID.randomUUID();
    int versionNo = 1;
    if (replaces) {
      versionNo = store.nextVersionNo(evidenceId);
    } else {
      store.insertRecord(evidenceId, u.assessmentId());
    }
    store.insertVersion(
        new NewVersion(
            versionRowId,
            evidenceId,
            versionNo,
            uploadId,
            cleaned.objectKey(),
            cleaned.integritySha256(),
            cleaned.classification(),
            origin.trustLevel(),
            origin.method(),
            u.uploadedBy(),
            json.writeValueAsString(provenance(u, cleaned))));
    store.insertScans(versionRowId, cleaned.scanReports(), json);
    if (replaces) {
      store.advanceRecord(evidenceId, versionNo);
    }
    store.markAccepted(uploadId, cleaned.rulesetVersion(), evidenceId);
    if (u.evidenceRequestId() != null) {
      if (requests.uploadAccepted(u.evidenceRequestId())) {
        audit.record(
            "evidenceRequestAnswered",
            AuditOutcome.SUCCESS,
            "evidence_request",
            u.evidenceRequestId().toString(),
            Map.of(
                "previousStatus", "requested",
                "status", "partially_collected",
                "uploadId", uploadId.toString()));
      }
    }
    for (String requirementId : u.requirementIds()) {
      store.insertMapping(versionRowId, version.versionId(), requirementId);
      transitions.recordEvidenceCollected(version, requirementId, List.of(evidenceId));
    }
    // Offered to linked assessments; it counts there only after somebody checked it for them.
    shared.offerOn(u.evidenceRequestId(), evidenceId, version, u.requirementIds());
    settled(u);
    outbox.append(
        "evidence.updated",
        "evidence_record",
        evidenceId.toString(),
        List.of(u.assessmentId().toString(), version.versionId().toString()));
    Map<String, String> details = new LinkedHashMap<>();
    details.put("evidenceId", evidenceId.toString());
    if (u.evidenceRequestId() != null) {
      details.put("evidenceRequestId", u.evidenceRequestId().toString());
    }
    details.put("evidenceVersion", String.valueOf(versionNo));
    if (u.collectionJobId() != null) {
      details.put("collectionJobId", u.collectionJobId().toString());
    }
    if (u.testJobId() != null) {
      details.put("testJobId", u.testJobId().toString());
    }
    details.put("trustLevel", origin.trustLevel());
    details.put("dlpOutcome", cleaned.dlpOutcome().name().toLowerCase(Locale.ROOT));
    details.put("dlpRulesetVersion", cleaned.rulesetVersion());
    details.put("requirements", String.valueOf(u.requirementIds().size()));
    IntakeReporter.addTo(details);
    audit.record(ACCEPTED, AuditOutcome.SUCCESS, "evidence_upload", uploadId.toString(), details);
    return new Result("accepted", true, evidenceId);
  }

  @Transactional
  public Result rejected(
      UUID uploadId, RejectionStage stage, String reason, String originalSha256) {
    Upload u = lock(uploadId);
    require(stage != null && validReason(reason), "INVALID_INPUT");
    require(originalSha256 == null || SHA256.matcher(originalSha256).matches(), "INVALID_INPUT");
    String code = stage.name().toLowerCase(Locale.ROOT);
    String hash = originalSha256 != null ? originalSha256 : u.receivedSha256();
    if ("rejected".equals(u.stage())) {
      require(
          code.equals(u.rejectionStage())
              && reason.equals(u.rejectionReason())
              && Objects.equals(hash, u.originalSha256()),
          "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    String before =
        switch (stage) {
          case SCAN -> "received";
          case PARSE -> "scanned";
          case DLP -> "parsed";
        };
    requireStage(u, before);
    if (originalSha256 != null) {
      requireScannedOriginal(u, originalSha256);
    }
    store.markRejected(uploadId, code, reason, hash);
    settled(u);
    return applied(REJECTED, uploadId, "rejected", Map.of("stage", code, "reason", reason));
  }

  @Transactional
  public Result failed(UUID uploadId, RejectionStage stage, String reason, boolean handover) {
    Upload u = lock(uploadId);
    require(stage != null && validReason(reason), "INVALID_INPUT");
    require(!handover || stage != RejectionStage.DLP, "INVALID_INPUT"); // DLP hands over to no one
    if ("failed".equals(u.stage())) {
      require(reason.equals(u.failureReason()), "CONFLICTING_OUTCOME");
      return unchanged(u);
    }
    if (TERMINAL.contains(u.stage())) {
      throw new Refused("UPLOAD_TERMINAL");
    }
    // Only the stage whose turn it is may fail the upload: a late repeat of an earlier stage's
    // message must not fail an upload that is doing fine (ADR-0010 amendment 9).
    String first =
        switch (stage) {
          case SCAN -> "created";
          case PARSE -> "scanned";
          case DLP -> "parsed";
        };
    String last =
        switch (stage) {
          case SCAN -> handover ? "scanned" : "received";
          case PARSE -> handover ? "parsed" : "scanned";
          case DLP -> "parsed";
        };
    require(reached(u, first), "STAGE_ORDER");
    require(ORDER.indexOf(u.stage()) <= ORDER.indexOf(last), "STAGE_PASSED");
    store.markFailed(uploadId, reason);
    settled(u);
    return applied(FAILED, uploadId, "failed", Map.of("reason", reason));
  }

  // ---------- Checks ----------

  private Upload lock(UUID uploadId) {
    return store.lockUpload(uploadId).orElseThrow(() -> new Refused("UNKNOWN_UPLOAD"));
  }

  private static void require(boolean condition, String code) {
    if (!condition) {
      throw new Refused(code);
    }
  }

  /**
   * A reported original must be the one scanned, i.e. the hash recorded on receipt (scan-to-parse
   * TOCTOU, pipeline review H1). Checked only after the stage checks, so out-of-order and terminal
   * calls keep their own codes (security review L1); a missing receipt hash is a mismatch (L2).
   * This compares two hashes the stages report: it detects content changed between stages when the
   * stages are honest, not a compromised parser or DLP host (TM-07 residual).
   */
  private static void requireScannedOriginal(Upload u, String originalSha256) {
    require(
        u.receivedSha256() != null && u.receivedSha256().equals(originalSha256),
        "ORIGINAL_HASH_MISMATCH");
  }

  /** The upload has no outcome yet and is at {@code stage} or further on. */
  private static boolean reached(Upload u, String stage) {
    return ORDER.indexOf(u.stage()) >= ORDER.indexOf(stage);
  }

  private static boolean scanRejected(Upload u) {
    return "rejected".equals(u.stage()) && "scan".equals(u.rejectionStage());
  }

  /**
   * The call needs the upload in {@code expected}. Callers answer matching repeats first, so a
   * report for an upload that is further on contradicts what is recorded.
   */
  private static void requireStage(Upload u, String expected) {
    if (expected.equals(u.stage())) {
      return;
    }
    require(!TERMINAL.contains(u.stage()), "UPLOAD_TERMINAL");
    throw new Refused(reached(u, expected) ? "CONFLICTING_OUTCOME" : "STAGE_ORDER");
  }

  /** A copy of the provenance without the times at which the stages ran. */
  private static JsonNode withoutTimes(JsonNode provenance) {
    JsonNode copy = provenance.deepCopy();
    copy.path("transformations").forEach(step -> ((ObjectNode) step).remove("at"));
    return copy;
  }

  private static boolean validVersion(String version) {
    return version != null && TOOL_VERSION.matcher(version).matches();
  }

  static boolean validReason(String reason) {
    return reason != null && REASON.matcher(reason).matches();
  }

  /**
   * The DLP stage's report: never a rejected outcome, only Core's packaged rule-set version (a
   * forged "clean" from another rule set is refused, TM-07), and a key under the upload's tenant.
   */
  private static void validate(Upload u, Cleaned c) {
    require(c != null && c.dlpOutcome() != null, "INVALID_INPUT");
    require(c.dlpOutcome() != DlpOutcome.REJECTED, "DLP_OUTCOME_REJECTED");
    require(DlpRuleset.packaged().version().equals(c.rulesetVersion()), "DLP_RULESET_MISMATCH");
    String prefix = TenantContextHolder.require().tenantId() + "/" + u.id() + "/";
    require(
        c.objectKey() != null
            && !c.objectKey().equals(u.objectKey())
            && c.objectKey().startsWith(prefix)
            && KEY_LEAF.matcher(c.objectKey().substring(prefix.length())).matches(),
        "INVALID_OBJECT_KEY");
    require(
        c.integritySha256() != null && SHA256.matcher(c.integritySha256()).matches(),
        "INVALID_INPUT");
    require(CLASSIFICATIONS.contains(c.classification()), "INVALID_INPUT");
    // Format only here; equality with the recorded hashes is checked after the stage checks.
    require(
        c.originalSha256() != null && SHA256.matcher(c.originalSha256()).matches(),
        "INVALID_INPUT");
    require(c.inputSha256() != null && SHA256.matcher(c.inputSha256()).matches(), "INVALID_INPUT");
    require(c.categories().size() <= 32, "INVALID_INPUT");
    for (String category : c.categories()) {
      require(category != null && CATEGORY.matcher(category).matches(), "INVALID_INPUT");
    }
    require(
        c.dlpOutcome() == DlpOutcome.CLEAN
            ? c.redactionCount() == 0 && c.categories().isEmpty()
            : c.redactionCount() >= 1 && !c.categories().isEmpty(),
        "INVALID_INPUT");
    require(c.transformations().size() <= 32, "INVALID_INPUT");
    for (Transformation t : c.transformations()) {
      require(
          t != null
              && STEPS.contains(t.step())
              && validVersion(t.tool())
              && validVersion(t.version())
              && t.at() != null,
          "INVALID_INPUT");
    }
  }

  // ---------- Results ----------

  private Result applied(String action, UUID uploadId, String stage, Map<String, String> extra) {
    Map<String, String> details = new LinkedHashMap<>(extra);
    details.put("stage", stage);
    IntakeReporter.addTo(details);
    audit.record(action, AuditOutcome.SUCCESS, "evidence_upload", uploadId.toString(), details);
    return new Result(stage, true, null);
  }

  /** The database has ended the job of the file (V38); the states of its test follow. */
  private void settled(Upload u) {
    if (u.testJobId() != null) {
      tests.settled(u.testJobId());
    }
  }

  private static Result unchanged(Upload u) {
    return new Result(u.stage(), false, u.evidenceId());
  }

  /** Where the file came from, as Core recorded it; nothing here is reported by a stage. */
  private record Origin(
      String sourceSystem,
      String sourceResource,
      String method,
      String identity,
      String collectorVersion,
      String trustLevel,
      String rationale,
      String resultSha256) {}

  private Origin origin(Upload u) {
    if (u.testJobId() != null) {
      CollectionOrigins.Origin t =
          tests.of(u.testJobId()).orElseThrow(() -> new Refused("ORIGIN_MISMATCH"));
      return new Origin(
          t.sourceSystem(),
          t.sourceResource(),
          "automatic",
          "psc-testing-service",
          t.collectorVersion(),
          TrustLevels.AUTOMATED_SCANNER,
          "Result of a security test that the platform ran; an assessor concludes what it means",
          t.resultSha256());
    }
    if (u.collectionJobId() == null) {
      return new Origin(
          SOURCE_SYSTEM,
          u.fileName(),
          "manual_upload",
          COLLECTOR_IDENTITY,
          COLLECTOR_VERSION,
          TrustLevels.MANUAL_UPLOAD,
          "Uploaded by a tenant user; the integrity hash does not establish authenticity",
          null);
    }
    CollectionOrigins.Origin o =
        origins.of(u.collectionJobId()).orElseThrow(() -> new Refused("ORIGIN_MISMATCH"));
    return new Origin(
        o.sourceSystem(),
        o.sourceResource(),
        "automatic",
        "psc-collector",
        o.collectorVersion(),
        o.scanResult() ? TrustLevels.AUTOMATED_SCANNER : TrustLevels.DIRECT_SYSTEM,
        "Read by the platform directly from the connected system",
        o.resultSha256());
  }

  /** The evidence-record.schema.json fields Core derives (no content, no object key). */
  private ObjectNode provenance(Upload u, Cleaned c) {
    Origin origin = origin(u);
    ObjectNode p = json.createObjectNode();
    p.put("sourceSystem", origin.sourceSystem());
    if (origin.sourceResource() != null) {
      p.put("sourceResource", origin.sourceResource());
    }
    p.put("collectionMethod", origin.method());
    ObjectNode collector = p.putObject("collector");
    collector.put("identity", origin.identity());
    collector.put("version", origin.collectorVersion());
    collector.put("principalId", u.uploadedBy().toString());
    p.put("collectedAt", u.receivedAt().toInstant().toString());
    p.put("integrityHash", c.integritySha256());
    p.put("classification", c.classification());
    p.putArray("assessmentScope").add(u.assessmentId().toString());
    p.put("trustLevel", origin.trustLevel());
    p.put("trustRationale", origin.rationale());
    ObjectNode pipeline = p.putObject("pipeline");
    pipeline.put("malwareScan", "clean");
    pipeline.put("scannerVersion", u.scannerVersion());
    pipeline.put("parserVersion", u.parserVersion());
    pipeline.put("uploadId", u.id().toString());
    pipeline.put("originalSha256", c.originalSha256());
    pipeline.put("intermediateSha256", c.inputSha256());
    ObjectNode dlp = pipeline.putObject("dlp");
    dlp.put("recogniserVersion", c.rulesetVersion());
    dlp.put("outcome", c.dlpOutcome().name().toLowerCase(Locale.ROOT));
    dlp.put("redactionCount", c.redactionCount());
    ArrayNode categories = dlp.putArray("categories");
    c.categories().forEach(categories::add);
    ArrayNode transformations = p.putArray("transformations");
    for (Transformation t : c.transformations()) {
      ObjectNode node = transformations.addObject();
      node.put("step", t.step());
      node.put("tool", t.tool());
      node.put("version", t.version());
      node.put("at", t.at().toString());
    }
    return p;
  }
}
