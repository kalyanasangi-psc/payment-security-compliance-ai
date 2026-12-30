package com.psc.core.reporting.internal;

import com.psc.core.reporting.internal.ReportService.ReportDetail;
import com.psc.core.reporting.internal.ReportService.ReportList;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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

/** Reports of an assessment: create, read, download, ask for a review (FR-REP). */
@RestController
@RequestMapping("/api/v1")
class ReportsController {

  /** Body of generateReport. */
  record NewReport(@NotNull @Size(max = 64) String reportType) {}

  /** Body of signOffReport: exactly the content the person read. */
  record NewSignOff(@NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String contentSha256) {}

  private final ReportService reports;
  private final ReportFiles files;
  private final Idempotency idempotency;
  private final Bodies bodies;

  ReportsController(
      ReportService reports, ReportFiles files, Idempotency idempotency, Bodies bodies) {
    this.reports = reports;
    this.files = files;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @PostMapping("/assessments/{assessmentId}/reports")
  @Authz("generateReport")
  @Transactional
  public ResponseEntity<Object> generateReport(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewReport body = bodies.bind(raw, NewReport.class);
    return idempotency.execute(
        "generateReport:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> reports.create(assessmentId, body.reportType()));
  }

  @GetMapping("/assessments/{assessmentId}/reports")
  @Authz("listReports")
  @Transactional(readOnly = true)
  public ReportList listReports(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return reports.list(assessmentId, limit, cursor);
  }

  @GetMapping("/reports/{reportId}")
  @Authz("getReport")
  @Transactional
  public ReportDetail getReport(@PathVariable UUID reportId) {
    return reports.get(reportId);
  }

  /**
   * A file made from the fixed content. Not in one transaction: making a file takes a moment and
   * must not hold a database connection.
   */
  @GetMapping("/reports/{reportId}/content")
  @Authz("getReportContent")
  public ResponseEntity<byte[]> getReportContent(
      @PathVariable UUID reportId, @RequestParam String format) {
    if (!ReportTemplate.FORMATS.contains(format)) {
      throw ApiException.badRequest("INVALID_REQUEST", "The format is not known");
    }
    byte[] file = files.make(format, () -> reports.printable(reportId, format));
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(
            MediaType.parseMediaType(
                switch (format) {
                  case "pdf" -> "application/pdf";
                  case "xlsx" ->
                      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                  default -> "application/json";
                }))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename("report-" + reportId + "." + format)
                .build()
                .toString())
        .header("X-Content-Type-Options", "nosniff")
        .body(file);
  }

  @PostMapping("/reports/{reportId}/approval-requests")
  @Authz("requestReportApproval")
  @Transactional
  public ResponseEntity<Object> requestReportApproval(
      @PathVariable UUID reportId, @RequestHeader("Idempotency-Key") UUID key) {
    return idempotency.execute(
        "requestReportApproval:" + reportId,
        key,
        "",
        HttpStatus.ACCEPTED,
        () -> reports.requestApproval(reportId));
  }

  @PostMapping("/reports/{reportId}/sign-off")
  @Authz("signOffReport")
  @Transactional
  public ResponseEntity<Object> signOffReport(
      @PathVariable UUID reportId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    NewSignOff body = bodies.bind(raw, NewSignOff.class);
    return idempotency.execute(
        "signOffReport:" + reportId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> reports.signOff(reportId, body.contentSha256(), raw, assertion));
  }
}
