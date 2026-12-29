package com.psc.core.evidence;

import java.io.Serial;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Pipeline-facing intake of upload stage results (ADR-0010 rev 3). The 1.5c HTTP adapter (mTLS,
 * service identity) calls it; in 1.5b it is a Java interface only.
 *
 * <p>No method takes a tenant: the tenant, assessment and assessment version come from the upload
 * row. Stage transitions are one-time and forward only. A repeated call with the same outcome is a
 * no-op ({@link Result#changed()} false); a conflicting, out-of-order or after-terminal call is
 * refused with {@link Refused} and audited. An upload whose tenant is not active is refused like an
 * unknown upload ({@code UNKNOWN_UPLOAD}).
 */
public interface EvidenceIntake {

  /** Malware scan verdict. */
  enum Verdict {
    CLEAN,
    REJECTED
  }

  /** Pipeline stage that rejected the content. */
  enum RejectionStage {
    SCAN,
    PARSE,
    DLP
  }

  /** Outcome of the DLP stage as reported to Core. */
  enum DlpOutcome {
    CLEAN,
    REDACTED,
    REJECTED
  }

  /** A transformation applied to the content (evidence-record.schema.json transformations). */
  record Transformation(String step, String tool, String version, Instant at) {}

  /**
   * The cleaned content the DLP stage wrote to the evidence bucket.
   *
   * @param objectKey evidence-bucket key; must lie under {@code <tenant>/<upload>/}
   * @param integritySha256 SHA-256 of the stored object (integrity, not authenticity)
   * @param classification data classification ({@code public|internal|confidential|restricted})
   * @param dlpOutcome must not be {@link DlpOutcome#REJECTED}
   * @param rulesetVersion DLP rule-set version used; must equal Core's packaged version
   * @param redactionCount number of redactions (0 when clean)
   * @param categories redacted categories (never the values)
   * @param transformations parse, redact and other steps applied
   * @param originalSha256 SHA-256 of the exact original bytes the scanner scanned; must equal the
   *     hash recorded on receipt
   * @param inputSha256 SHA-256 of the intermediate object the DLP stage read; must equal the hash
   *     the parser reported with {@link #parsed}
   * @param scanReports findings of scanner reports in the file, read after DLP
   */
  record Cleaned(
      String objectKey,
      String integritySha256,
      String classification,
      DlpOutcome dlpOutcome,
      String rulesetVersion,
      int redactionCount,
      List<String> categories,
      List<Transformation> transformations,
      String originalSha256,
      String inputSha256,
      List<ScanReport> scanReports) {

    public Cleaned {
      categories = List.copyOf(categories);
      transformations = List.copyOf(transformations);
      scanReports = List.copyOf(scanReports);
    }

    /** A file without a scanner report. */
    public Cleaned(
        String objectKey,
        String integritySha256,
        String classification,
        DlpOutcome dlpOutcome,
        String rulesetVersion,
        int redactionCount,
        List<String> categories,
        List<Transformation> transformations,
        String originalSha256,
        String inputSha256) {
      this(
          objectKey,
          integritySha256,
          classification,
          dlpOutcome,
          rulesetVersion,
          redactionCount,
          categories,
          transformations,
          originalSha256,
          inputSha256,
          List.of());
    }
  }

  /**
   * What a scanner reported. Nothing in it decides about a requirement; null: the report does not
   * say.
   *
   * @param completed whether the tool says that it finished
   * @param components parts of a parts list
   * @param findings findings in the report; {@code items} are the most severe of them
   * @param notUnderstood entries without a name
   */
  record ScanReport(
      String format,
      String tool,
      String toolVersion,
      String target,
      Instant scannedAt,
      Boolean completed,
      Integer components,
      int findings,
      int notUnderstood,
      List<ScanFinding> items) {

    public ScanReport {
      items = List.copyOf(items);
    }
  }

  /** A finding: names and places, never code or the text of a match. */
  record ScanFinding(
      String rule,
      String title,
      String severity,
      String component,
      String componentVersion,
      String fixedVersion,
      String place,
      Integer line) {}

  /**
   * Result of a call.
   *
   * @param stage the upload's internal stage after the call
   * @param changed false for a same-outcome replay
   * @param evidenceId the evidence record, once accepted (else null)
   */
  record Result(String stage, boolean changed, UUID evidenceId) {}

  /** A refused call; {@link #code()} is a stable reason. */
  final class Refused extends RuntimeException {

    @Serial private static final long serialVersionUID = 1L;

    private final String code;

    public Refused(String code) {
      super(code);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  /** The object arrived in quarantine: its SHA-256 and size. */
  Result received(UUID uploadId, String sha256, long sizeBytes);

  /** Scan verdict; {@link Verdict#REJECTED} rejects the upload at the scan stage. */
  Result scanned(UUID uploadId, String scannerVersion, Verdict verdict, String reason);

  /**
   * The parser wrote its intermediate output.
   *
   * @param intermediateSha256 SHA-256 of that output, which the DLP stage's input must match
   * @param originalSha256 SHA-256 of the original the parser read, which must be the scanned one
   *     ({@code ORIGINAL_HASH_MISMATCH} otherwise)
   */
  Result parsed(
      UUID uploadId, String parserVersion, String intermediateSha256, String originalSha256);

  /**
   * The DLP stage stored the cleaned content: creates the evidence record, version and mappings.
   */
  Result accepted(UUID uploadId, Cleaned cleaned);

  /**
   * Rejected at a stage; only the original's hash, size, type and the reason are kept.
   *
   * @param originalSha256 hash of the original; null means the hash recorded on receipt; when given
   *     it must equal that hash ({@code ORIGINAL_HASH_MISMATCH} otherwise)
   */
  Result rejected(UUID uploadId, RejectionStage stage, String reason, String originalSha256);

  /**
   * Processing failed at a stage (not a content verdict). Counts only while it is that stage's
   * turn: {@code STAGE_PASSED} once the upload has moved on, {@code STAGE_ORDER} before.
   *
   * @param handover the stage has reported its result but could not send the next stage's message;
   *     then also accepted right after that result. Not for the DLP stage, which sends none.
   */
  Result failed(UUID uploadId, RejectionStage stage, String reason, boolean handover);
}
