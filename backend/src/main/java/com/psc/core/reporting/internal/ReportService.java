package com.psc.core.reporting.internal;

import com.psc.core.assessment.DraftReports;
import com.psc.core.assessors.AssessorStanding;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.reporting.internal.persistence.ReportStore;
import com.psc.core.reporting.internal.persistence.ReportStore.NewReport;
import com.psc.core.reporting.internal.persistence.ReportStore.Row;
import com.psc.core.reporting.internal.persistence.ReportStore.SignOff;
import com.psc.core.reporting.internal.persistence.ReportTextStore;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Reports of the assessments in the caller's scope (FR-REP-01/03/04). */
@Service
@Transactional
class ReportService implements DraftReports {

  static final int PER_HOUR = 20;

  /** Of one type and version. More are made only of changed results, so none is ever locked out. */
  static final int OF_ONE_TYPE = 100;

  /** Bytes of content; the database refuses more. */
  static final int MAX_CONTENT = 4 * 1024 * 1024;

  static final Set<Role> MAY_CREATE =
      Set.of(
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.INTERNAL_ASSESSOR,
          Role.EXTERNAL_ASSESSOR);

  /**
   * @param state none, pending, approved or rejected
   */
  record Approval(String state, String by, String at) {}

  /**
   * An assessor's sign-off.
   *
   * @param applies the results are still the ones that were signed off
   */
  record SignOffView(
      String by,
      String at,
      String qualification,
      String qualifiedUntil,
      boolean sample,
      boolean applies) {}

  /**
   * @param resultsChanged the version's results are no longer those of the report
   * @param earlierVersion the assessment has a newer version
   */
  record ReportView(
      UUID reportId,
      UUID assessmentId,
      int assessmentVersionNo,
      String reportType,
      String title,
      String label,
      List<String> formats,
      String contentSha256,
      String createdAt,
      String createdBy,
      boolean resultsChanged,
      boolean earlierVersion,
      Approval approval,
      boolean mayRequestApproval,
      SignOffView signOff,
      boolean maySignOff) {

    ReportView {
      formats = List.copyOf(formats);
    }
  }

  record ReportList(List<ReportView> items, String nextCursor, boolean mayCreate) {

    ReportList {
      items = List.copyOf(items);
    }
  }

  record ReportDetail(ReportView report, String statement, ReportContent content) {}

  /** What a file is made from: the fixed content and the label it has now. */
  record Printable(
      UUID reportId,
      ReportContent content,
      String contentJson,
      String sha256,
      ReportLabel label,
      String approvedBy,
      OffsetDateTime approvedAt,
      SignOffView signOff) {

    String statement() {
      return ReportLabel.statement(signOff != null && signOff.sample());
    }

    /** The label on every page and sheet. */
    String heading() {
      return label == ReportLabel.QUALIFIED_ASSESSOR_REVIEWED
              && signOff != null
              && !signOff.applies()
          ? label.text() + " (no longer applies)"
          : label.text();
    }

    /** Who looked at the report, for people. */
    String review() {
      String text =
          approvedBy == null
              ? "Not reviewed by a second person"
              : "Reviewed by " + approvedBy + " on " + approvedAt.toLocalDate();
      if (signOff == null) {
        return text;
      }
      return text
          + ". Signed off by the outside assessor "
          + signOff.by()
          + " ("
          + signOff.qualification()
          + ", recorded until "
          + signOff.qualifiedUntil()
          + ") on "
          + signOff.at().substring(0, 10)
          + (signOff.applies()
              ? ""
              : ". The results have changed since then, so the sign-off no longer applies");
    }
  }

  private static final String TESTS = ReportTemplate.Type.SECURITY_TEST_REQUIREMENT.code();

  private final ReportStore store;
  private final ReportTextStore texts;
  private final ReportBuilder builder;
  private final VersionLookup versions;
  private final ReviewTasks reviews;
  private final Members members;
  private final AssessorStanding assessors;
  private final StepUp stepUp;
  private final AuditLog audit;
  private final JsonMapper json;

  ReportService(
      ReportStore store,
      ReportTextStore texts,
      ReportBuilder builder,
      VersionLookup versions,
      ReviewTasks reviews,
      Members members,
      AssessorStanding assessors,
      StepUp stepUp,
      AuditLog audit,
      JsonMapper json) {
    this.store = store;
    this.texts = texts;
    this.builder = builder;
    this.versions = versions;
    this.reviews = reviews;
    this.members = members;
    this.assessors = assessors;
    this.stepUp = stepUp;
    this.audit = audit;
    this.json = json;
  }

  @Override
  public boolean exists(UUID versionId) {
    String type = ReportTemplate.Type.COMPLIANCE_GAP_ASSESSMENT.code();
    return versions
        .byId(versionId)
        .filter(v -> store.exists(versionId, type, builder.fingerprint(v)))
        .isPresent();
  }

  /** The gap assessment of the present results, if there is none yet. */
  void makeDraft(UUID assessmentId, UUID versionId) {
    VersionContext version = visible(versions.current(assessmentId).orElse(null));
    if (version.versionId().equals(versionId) && !exists(versionId)) {
      create(version, ReportTemplate.Type.COMPLIANCE_GAP_ASSESSMENT.code());
    }
  }

  /** Makes a report of the current version. Returns its id. */
  Map<String, Object> create(UUID assessmentId, String reportType) {
    return create(visible(versions.current(assessmentId).orElse(null)), reportType);
  }

  private Map<String, Object> create(VersionContext version, String reportType) {
    UUID assessmentId = version.assessmentId();
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    ReportTemplate.Type type =
        ReportTemplate.Type.of(reportType)
            .orElseThrow(
                () -> ApiException.badRequest("INVALID_REQUEST", "The report type is not known"));
    if (!shownTo(type.code())) {
      throw ApiException.notFound();
    }
    // One at a time: the counts below stay true, and nobody waits with a database connection.
    if (!store.lock(assessmentId)) {
      throw ApiException.conflict(
          "REPORT_IN_PROGRESS", "Another report of this assessment is being made; try again");
    }
    if (store.lastHour(assessmentId) >= PER_HOUR) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS,
          "REPORT_LIMIT",
          "At most " + PER_HOUR + " reports an hour are made of an assessment");
    }
    ReportTemplate template = builder.template(type, version.packVersionId());
    // Several reads make a report; one that others changed in between would not agree with itself.
    String before = builder.fingerprint(version, type.code());
    if (store.count(version.versionId(), type.code()) >= OF_ONE_TYPE
        && store.exists(version.versionId(), type.code(), before)) {
      throw ApiException.conflict(
          "REPORT_UNCHANGED", "There is a report of these results already; use that one");
    }
    ReportContent content =
        builder.build(
            version,
            template,
            OffsetDateTime.now(ZoneOffset.UTC),
            texts.about(version.versionId(), builder.fingerprint(version)));
    if (!before.equals(builder.fingerprint(version, type.code()))) {
      throw ApiException.conflict(
          "RESULTS_CHANGED", "The results changed while the report was made; try again");
    }
    String text = json.writeValueAsString(content);
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > MAX_CONTENT) {
      throw new ApiException(
          HttpStatus.UNPROCESSABLE_CONTENT, "REPORT_TOO_LARGE", "The report is too large");
    }
    String sha256 = sha256(bytes);
    UUID id = UUID.randomUUID();
    store.insert(
        new NewReport(
            id,
            assessmentId,
            version.versionId(),
            type.code(),
            template.templateId(),
            type.title(),
            template.formats(),
            label(content).code(),
            text,
            sha256,
            before,
            me));
    audit.record(
        "generateReport",
        AuditOutcome.SUCCESS,
        "report",
        id.toString(),
        Map.of(
            "assessmentId", assessmentId.toString(),
            "versionNo", Integer.toString(version.versionNo()),
            "reportType", type.code(),
            "contentSha256", sha256));
    return Map.of("reportId", id.toString());
  }

  /** A text of the AI makes the report a draft until somebody has reviewed it (FR-REP-03). */
  private static ReportLabel label(ReportContent content) {
    return content.limitations().contains(ReportBuilder.HAS_AI_TEXT)
        ? ReportLabel.AI_GENERATED_DRAFT
        : ReportLabel.INTERNAL_READINESS;
  }

  @Transactional(readOnly = true)
  public ReportList list(UUID assessmentId, Integer limit, String cursor) {
    visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    List<Row> rows =
        store.page(
            assessmentId,
            Cursors.decodeLong(cursor).orElse(null),
            size + 1,
            shownTo(TESTS) ? null : TESTS);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      next = Cursors.encode(Long.toString(rows.get(size - 1).seq()));
    }
    return new ReportList(views(rows), next, TenantContextHolder.require().hasAnyRole(MAY_CREATE));
  }

  /** The whole content, so reading it is audited like a download. */
  public ReportDetail get(UUID reportId) {
    Row row = usable(reportId);
    String text = content(row);
    audit.record(
        "getReport",
        AuditOutcome.SUCCESS,
        "report",
        reportId.toString(),
        Map.of("label", row.label(), "contentSha256", row.sha256()));
    ReportView view = views(List.of(row)).getFirst();
    return new ReportDetail(
        view,
        ReportLabel.statement(view.signOff() != null && view.signOff().sample()),
        json.readValue(text, ReportContent.class));
  }

  /** What a download needs; the download is audited. */
  Printable printable(UUID reportId, String format) {
    Row row = usable(reportId);
    if (!row.formats().contains(format)) {
      throw ApiException.badRequest(
          "FORMAT_NOT_AVAILABLE", "The report is not available in this format");
    }
    String text = content(row);
    audit.record(
        "getReportContent",
        AuditOutcome.SUCCESS,
        "report",
        reportId.toString(),
        Map.of("format", format, "label", row.label(), "contentSha256", row.sha256()));
    return new Printable(
        reportId,
        json.readValue(text, ReportContent.class),
        text,
        row.sha256(),
        ReportLabel.of(row.label()),
        row.approvedBy() == null
            ? null
            : members
                .emails(Set.of(row.approvedBy()))
                .getOrDefault(row.approvedBy(), "a former member"),
        row.approvedAt(),
        views(List.of(row)).getFirst().signOff());
  }

  /** Asks a second person to review a report. */
  Map<String, Object> requestApproval(UUID reportId) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Row row = usable(reportId);
    VersionContext version = versions.byId(row.versionId()).orElseThrow();
    versions.lockShared(row.versionId());
    if (row.approvedBy() != null) {
      throw ApiException.conflict("REPORT_APPROVED", "The report has been reviewed already");
    }
    if (pending(row)) {
      throw ApiException.conflict("REVIEW_PENDING", "The report waits for a review already");
    }
    UUID review =
        reviews.raise(
            new ReviewTasks.NewTask(
                row.assessmentId(),
                row.versionId(),
                version.productId(),
                ReviewKind.REPORT_APPROVAL,
                "report",
                reportId.toString(),
                me,
                TESTS.equals(row.reportType())
                    ? Map.of(ReviewTasks.NOT_FOR_SINGLE_ASSESSMENTS, true)
                    : Map.of()));
    audit.record(
        "requestReportApproval",
        AuditOutcome.SUCCESS,
        "report",
        reportId.toString(),
        Map.of("reviewId", review.toString(), "contentSha256", row.sha256()));
    return Map.of("reviewId", review.toString());
  }

  /**
   * The outside assessor puts their name to the results this report shows (FR-ASR-03). Bound to the
   * exact content: a result that changes afterwards ends it.
   */
  Map<String, Object> signOff(UUID reportId, String contentSha256, Object raw, String assertion) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Row row = usable(reportId);
    // From here on nobody records an answer, a status or a scope decision for this version.
    versions.lockForFacts(row.versionId());
    VersionContext version = versions.current(row.assessmentId()).orElseThrow();
    Map<String, String> details =
        new HashMap<>(
            stepUp.verify("signOffReport", "report", reportId.toString(), raw, assertion));
    if (!row.sha256().equals(contentSha256)) {
      throw ApiException.conflict("REPORT_CHANGED", "This is not the report that was shown");
    }
    if (row.label().equals(ReportLabel.QUALIFIED_ASSESSOR_REVIEWED.code())) {
      throw ApiException.conflict("REPORT_SIGNED_OFF", "The report has been signed off already");
    }
    if (ownDraft(row, me, members.emails(new HashSet<>(List.of(row.createdBy(), me))))) {
      throw ApiException.conflict(
          "REPORT_OWN_DRAFT",
          "The report contains text of an AI and you made it; somebody else has to review it first");
    }
    if (!version.versionId().equals(row.versionId())
        || !builder.fingerprint(version, row.reportType()).equals(row.fingerprint())) {
      throw ApiException.conflict(
          "RESULTS_CHANGED", "The results have changed since the report was made; make a new one");
    }
    content(row); // intact
    AssessorStanding.Standing standing = assessors.require(version);
    UUID id = UUID.randomUUID();
    store.signOff(id, row, me, standing);
    details.put("signOffId", id.toString());
    details.put("contentSha256", row.sha256());
    details.put("resultsFingerprint", row.fingerprint());
    details.put("qualificationId", standing.qualificationId().toString());
    details.put("declarationId", standing.declarationId().toString());
    audit.record("signOffReport", AuditOutcome.SUCCESS, "report", reportId.toString(), details);
    return Map.of("signOffId", id.toString());
  }

  /** A draft with text of an AI that this person made, whichever of their accounts they used. */
  private static boolean ownDraft(Row row, UUID me, Map<UUID, String> emails) {
    String by = emails.get(row.createdBy());
    return row.label().equals(ReportLabel.AI_GENERATED_DRAFT.code())
        && (row.createdBy().equals(me) || by != null && by.equalsIgnoreCase(emails.get(me)));
  }

  // ---------- For the review ----------

  UUID createdBy(UUID reportId) {
    return store.find(reportId).orElseThrow(ApiException::notFound).createdBy();
  }

  ReviewOutcomes.Subject describe(UUID reportId) {
    Row row = store.find(reportId).orElseThrow(ApiException::notFound);
    ReportView view = views(List.of(row)).getFirst();
    return new ReviewOutcomes.Subject(
        row.title(),
        List.of(
            new ReviewOutcomes.Detail("report_type", row.reportType()),
            new ReviewOutcomes.Detail("report_label", row.label()),
            new ReviewOutcomes.Detail("created_at", view.createdAt()),
            new ReviewOutcomes.Detail("created_by", view.createdBy()),
            new ReviewOutcomes.Detail(
                "results_since",
                view.earlierVersion() || view.resultsChanged() ? "changed" : "unchanged"),
            new ReviewOutcomes.Detail("sha256", row.sha256())));
  }

  void approve(UUID reportId, UUID by) {
    if (!store.approve(reportId, ReportLabel.CUSTOMER_REVIEWED.code(), by)) {
      throw ApiException.conflict("REPORT_APPROVED", "The report has been reviewed already");
    }
    audit.record(
        "approveReport",
        AuditOutcome.SUCCESS,
        "report",
        reportId.toString(),
        Map.of(
            "label", store.find(reportId).orElseThrow().label(),
            "contentSha256", store.find(reportId).orElseThrow().sha256()));
  }

  // ---------- Helpers ----------

  private String content(Row row) {
    String text = store.content(row.id());
    if (!sha256(text.getBytes(StandardCharsets.UTF_8)).equals(row.sha256())) {
      throw new IllegalStateException("The content of report " + row.id() + " was changed");
    }
    return text;
  }

  private boolean pending(Row row) {
    return reviews.live(row.versionId()).stream()
        .anyMatch(t ->
            t.kind() == ReviewKind.REPORT_APPROVAL && t.subjectRef().equals(row.id().toString()));
  }

  private List<ReportView> views(List<Row> rows) {
    boolean mayAsk = TenantContextHolder.require().hasAnyRole(MAY_CREATE);
    boolean assessor = TenantContextHolder.require().hasAnyRole(Set.of(Role.EXTERNAL_ASSESSOR));
    Map<UUID, SignOff> signed =
        store.signOffs(rows.stream().map(Row::id).collect(Collectors.toSet()));
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Set<UUID> people = new HashSet<>(Set.of(me));
    signed.values().forEach(s -> people.add(s.userId()));
    Map<UUID, VersionContext> of = new HashMap<>();
    Map<String, String> now = new HashMap<>();
    Map<UUID, Integer> latest = new HashMap<>();
    for (Row r : rows) {
      people.add(r.createdBy());
      if (r.approvedBy() != null) {
        people.add(r.approvedBy());
      }
      of.computeIfAbsent(r.versionId(), v -> versions.byId(v).orElseThrow());
      now.computeIfAbsent(
          r.versionId() + r.reportType(),
          k -> builder.fingerprint(of.get(r.versionId()), r.reportType()));
      latest.computeIfAbsent(r.assessmentId(), a -> versions.current(a).orElseThrow().versionNo());
    }
    Map<UUID, String> emails = members.emails(people);
    return rows.stream()
        .map(r -> {
          VersionContext version = of.get(r.versionId());
          Approval approval = approval(r, emails);
          boolean changed = !now.get(r.versionId() + r.reportType()).equals(r.fingerprint());
          boolean earlier = version.versionNo() < latest.get(r.assessmentId());
          SignOff s = signed.get(r.id());
          return new ReportView(
              r.id(),
              r.assessmentId(),
              version.versionNo(),
              r.reportType(),
              r.title(),
              r.label(),
              r.formats(),
              r.sha256(),
              r.createdAt().toInstant().toString(),
              emails.get(r.createdBy()),
              changed,
              earlier,
              approval,
              mayAsk && Set.of("none", "rejected").contains(approval.state()),
              s == null
                  ? null
                  : new SignOffView(
                      emails.getOrDefault(s.userId(), "a former member"),
                      s.signedAt().toInstant().toString(),
                      s.qualification(),
                      s.qualifiedUntil().toString(),
                      s.sample(),
                      !changed && !earlier),
              assessor && s == null && !changed && !earlier && !ownDraft(r, me, emails));
        })
        .toList();
  }

  private Approval approval(Row r, Map<UUID, String> emails) {
    if (r.approvedBy() != null) {
      return new Approval(
          "approved", emails.get(r.approvedBy()), r.approvedAt().toInstant().toString());
    }
    if (pending(r)) {
      return new Approval("pending", null, null);
    }
    boolean rejected =
        reviews
            .latestDecision(r.versionId(), ReviewKind.REPORT_APPROVAL, r.id().toString())
            .filter("reject"::equals)
            .isPresent();
    return new Approval(rejected ? "rejected" : "none", null, null);
  }

  private Row usable(UUID reportId) {
    Row row = store.find(reportId).orElseThrow(ApiException::notFound);
    visible(versions.byId(row.versionId()).orElse(null));
    if (!shownTo(row.reportType())) {
      throw ApiException.notFound();
    }
    return row;
  }

  /** The plan of tests is not shown to somebody limited to single assessments (TM-79). */
  private static boolean shownTo(String reportType) {
    return !TESTS.equals(reportType) || !TenantContextHolder.require().limitedToAssessments();
  }

  private static VersionContext visible(VersionContext version) {
    TenantContext me = TenantContextHolder.require();
    if (version == null || !me.canAccess(version.productId(), version.assessmentId())) {
      throw ApiException.notFound();
    }
    return version;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
