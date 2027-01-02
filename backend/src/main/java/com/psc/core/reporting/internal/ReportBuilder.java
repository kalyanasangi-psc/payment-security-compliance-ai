package com.psc.core.reporting.internal;

import com.psc.core.assessment.AssessmentFacts;
import com.psc.core.assessment.AssessmentFacts.Facts;
import com.psc.core.assessment.AssessmentFacts.ScopeDecision;
import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.findings.GapClass;
import com.psc.core.findings.Remediations;
import com.psc.core.findings.Remediations.Reported;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.PackVersion;
import com.psc.core.packregistry.PackCatalogue.ReportBasis;
import com.psc.core.packregistry.PackCatalogue.ReportedRequirement;
import com.psc.core.reporting.ReportDrafts.Basis;
import com.psc.core.reporting.ReportDrafts.Count;
import com.psc.core.reporting.ReportDrafts.Gap;
import com.psc.core.reporting.internal.ReportContent.Column;
import com.psc.core.reporting.internal.ReportContent.Field;
import com.psc.core.reporting.internal.ReportContent.Item;
import com.psc.core.reporting.internal.ReportContent.Section;
import com.psc.core.reporting.internal.ReportContent.Table;
import com.psc.core.reporting.internal.ReportTemplate.Part;
import com.psc.core.reporting.internal.ReportTemplate.Source;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testing.RequiredTests;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Conclusion;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collector;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Puts a report together from the recorded results. Every requirement of the version is counted,
 * missing values are named as missing, and nothing is concluded here that is not recorded.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReportBuilder {

  /** What a name is replaced with when it makes a claim no report may make (G13). */
  static final String NAME_WITHHELD = "[Name not shown: it contains wording a report must not use]";

  /** No section of a pack is called so. */
  static final String AI_SECTION = "platform.ai-text";

  /**
   * Among the limitations of every report with a text of an AI; the database looks for it (V53).
   */
  static final String HAS_AI_TEXT = "This report contains text that an AI wrote.";

  static final String AI_WROTE_IT =
      "An AI wrote the following text about the numbers and gaps of this report. Each number was put"
          + " in from the recorded results, with its meaning in brackets; the AI chose where it"
          + " stands. The text itself is no result; what counts are the sections after it.";

  private static final String TESTS_NOTE =
      "Only harmless tests are offered. They replace neither the scan of an approved vendor nor a"
          + " penetration test. What nobody has said yet is shown as unknown.";

  /** As the portal says it. None of them says that a person judged the result. */
  static final Map<String, String> STATES =
      Map.of(
          "not_needed", "Not needed",
          "planned", "Needed, not planned yet",
          "awaiting_authorization", "Planned, not permitted yet",
          "authorized", "Permitted",
          "running", "Running",
          "pending_results", "Done; its result is being checked",
          "completed", "Done; a person says what the result shows",
          "blocked", "Cannot be done");

  private static final String NOT_COVERED =
      "None by this platform. Test reports from elsewhere are not compared yet.";

  /** Attributes of a test whose values are codes of the pack format. */
  private static final Set<String> CODES =
      Set.of(
          "frequency",
          "network_perspective",
          "credentials",
          "automation_feasibility",
          "authorization",
          "laboratory_involvement");

  private static final int MAX_GAPS = 100;

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT);

  /** Everything the report is made from, read once. */
  private record Data(
      VersionContext version,
      Facts facts,
      PackVersion pack,
      ReportBasis basis,
      List<Map<String, Object>> statuses,
      Map<String, Conclusion> conclusions,
      Map<String, Conclusion.Original> reasons,
      List<Reported> measures,
      List<EvidenceDirectory.Item> evidence,
      Map<UUID, String> people,
      Set<String> fixed,
      AtomicBoolean byAnAi) {}

  private final AssessmentFacts assessments;
  private final RequirementStatuses statuses;
  private final Remediations remediations;
  private final EvidenceDirectory evidence;
  private final PackCatalogue catalogue;
  private final Members members;
  private final Guardrails guardrails;
  private final RequiredTests tests;

  ReportBuilder(
      AssessmentFacts assessments,
      RequirementStatuses statuses,
      Remediations remediations,
      EvidenceDirectory evidence,
      PackCatalogue catalogue,
      Members members,
      Guardrails guardrails,
      RequiredTests tests) {
    this.assessments = assessments;
    this.statuses = statuses;
    this.remediations = remediations;
    this.evidence = evidence;
    this.catalogue = catalogue;
    this.members = members;
    this.guardrails = guardrails;
    this.tests = tests;
  }

  /**
   * Changes with every change of what reports show: results, measures, scope, evidence that comes
   * or becomes too old, and a defect of the pack. The state of the assessment is no result.
   */
  String fingerprint(VersionContext version, String reportType) {
    String results = fingerprint(version);
    // This one also shows the plan of the tests and where each stands.
    return ReportTemplate.Type.SECURITY_TEST_REQUIREMENT.code().equals(reportType)
        ? sha256(results + '\n' + tests.all(version))
        : results;
  }

  String fingerprint(VersionContext version) {
    UUID versionId = version.versionId();
    boolean defective = catalogue.version(version.packVersionId()).orElseThrow().defective();
    StringBuilder all = new StringBuilder(statuses.results(versionId).fingerprint());
    remediations.all(versionId).stream()
        .map(m -> m.remediationId() + ":" + m.rowVersion())
        .sorted()
        .forEach(m -> all.append('\n').append(m));
    assessments
        .facts(versionId)
        .orElseThrow()
        .scope()
        .forEach(s -> all.append('\n').append(s.fingerprint()));
    evidence.accepted(versionId).stream()
        .map(e -> e.requirementId() + ":" + e.evidenceId() + ":" + e.evidenceVersion() + e.read())
        .sorted()
        .forEach(e -> all.append('\n').append(e));
    outdated(versionId).forEach(b -> all.append('\n').append(b.get("message")));
    all.append('\n').append(defective);
    return sha256(all.toString());
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  ReportTemplate template(ReportTemplate.Type type, UUID packVersionId) {
    return ReportTemplate.choose(type, catalogue.reportBasis(packVersionId).templates());
  }

  /**
   * @param written what an AI wrote about exactly these results; shown in reports that have a
   *     summary, before it and marked
   */
  ReportContent build(
      VersionContext version, ReportTemplate template, OffsetDateTime now, List<String> written) {
    Data d = read(version);
    List<Section> sections = new ArrayList<>();
    byAnAi(template, written, d).ifPresent(sections::add);
    template.parts().forEach(p -> sections.add(section(p, d)));
    ReportContent made =
        new ReportContent(
            "1.0",
            template.type().code(),
            template.type().title(),
            template.templateId(),
            now.toInstant().toString(),
            about(d, now),
            sections,
            limitations(d));
    // The fixed texts are known only now: the parts above add to them.
    Set<String> fixed = d.fixed().stream().map(ReportBuilder::visible).collect(Collectors.toSet());
    ReportContent content = shown(made, fixed);
    requireWording(content, fixed);
    return content;
  }

  private Optional<Section> byAnAi(ReportTemplate template, List<String> written, Data d) {
    // Checked when it was written. One that the rules of today refuse stops no report.
    List<String> texts = written.stream().filter(t -> guardrails.freeText(t).isEmpty()).toList();
    boolean summary =
        template.parts().stream()
            .anyMatch(
                p -> p.source() == Source.GAP_SUMMARY || p.source() == Source.MANAGEMENT_SUMMARY);
    if (texts.isEmpty() || !summary) {
      return Optional.empty();
    }
    List<String> notes = new ArrayList<>();
    notes.add(AI_WROTE_IT);
    texts.forEach(t -> notes.add(written(d, "ai", t)));
    return Optional.of(
        new Section(AI_SECTION, "Written by an AI", notes, List.of(), null, List.of()));
  }

  /** What an AI may write about: numbers and gaps as the report shows them. */
  Basis basis(VersionContext version) {
    String about = fingerprint(version);
    Data d = read(version);
    List<Count> counts = new ArrayList<>();
    counts.add(new Count("requirements", "Requirements in all", d.statuses().size()));
    counts.add(
        new Count("apply", "Apply", d.statuses().stream().filter(ReportBuilder::applies).count()));
    counts.add(new Count("do_not_apply", "Do not apply", applicability(d, "not_applicable")));
    Map<String, Long> results = new LinkedHashMap<>();
    d.statuses().forEach(s -> results.merge(Words.result(s), 1L, Long::sum));
    results.forEach((result, n) -> counts.add(new Count(slug("result", result), result, n)));
    Map<GapClass, Integer> gaps = gaps(d);
    counts.add(new Count("gaps", "Gaps", gaps.values().stream().mapToInt(Integer::intValue).sum()));
    gaps.forEach(
        (gap, n) -> counts.add(new Count("gap_" + gap.code(), "Gaps: " + Words.of(gap.code()), n)));
    counts.add(
        new Count(
            "open_measures",
            "Open measures",
            d.measures().stream().filter(m -> !closed(m)).count()));
    counts.add(
        new Count(
            "gaps_without_measure",
            "Gaps without a measure",
            d.statuses().stream()
                .filter(s -> GapClass.of(s).isPresent() && measure(d, id(s)) == null)
                .count()));
    List<Gap> named =
        d.statuses().stream()
            .filter(s -> GapClass.of(s).isPresent())
            .limit(MAX_GAPS)
            .map(s -> {
              Reported m = measure(d, id(s));
              return new Gap(
                  id(s),
                  title(d, id(s)),
                  Boolean.TRUE.equals(s.get("critical")),
                  Words.of(GapClass.of(s).orElseThrow().code()),
                  m == null ? null : Words.of(m.status()));
            })
            .toList();
    if (!about.equals(fingerprint(version))) {
      throw ReportDraftsService.changed();
    }
    return new Basis(
        about,
        counts,
        named,
        d.statuses().stream().filter(s -> GapClass.of(s).isPresent()).count() > named.size());
  }

  private static String slug(String before, String label) {
    String name = before + "_" + label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
    return name.substring(0, Math.min(name.length(), 64));
  }

  private Data read(VersionContext version) {
    List<Map<String, Object>> all = statuses.export(version.versionId(), version.versionNo());
    List<Reported> measures = remediations.all(version.versionId());
    ReportBasis basis = catalogue.reportBasis(version.packVersionId());
    Set<UUID> people =
        measures.stream().map(Reported::ownerUserId).collect(Collectors.toCollection(HashSet::new));
    TenantContextHolder.require().userId().ifPresent(people::add);
    all.stream().map(ReportBuilder::acceptedBy).filter(Objects::nonNull).forEach(people::add);
    // Text of the pack and checksums are not a person's words and are not checked as such.
    Set<String> fixed = new HashSet<>();
    fixed.add(basis.standardName());
    fixed.add(basis.standardName() + " " + basis.standardVersion());
    basis
        .requirements()
        .forEach((id, r) -> {
          fixed.add(r.title());
          fixed.add(id + ": " + r.title());
        });
    return new Data(
        version,
        assessments.facts(version.versionId()).orElseThrow(),
        catalogue.version(version.packVersionId()).orElseThrow(),
        basis,
        all,
        statuses.conclusions(version.versionId()),
        statuses.applicabilityReasons(version.versionId()),
        measures,
        evidence.accepted(version.versionId()),
        members.emails(people),
        fixed,
        new AtomicBoolean());
  }

  // ---------- In every report ----------

  private List<Field> about(Data d, OffsetDateTime now) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    return List.of(
        new Field("assessment", "Assessment", name(d.facts().name())),
        new Field("version", "Version of the assessment", "" + d.version().versionNo()),
        new Field(
            "assessment_state",
            "State of the assessment",
            Words.of(
                d.facts().closedReason() == null
                    ? d.version().lifecycleState()
                    : d.facts().closedReason())),
        new Field("product", "Product", name(d.facts().product())),
        new Field(
            "environment",
            "Environment",
            name(d.facts().environment()) + " (" + Words.of(d.facts().environmentKind()) + ")"),
        new Field(
            "standard", "Standard", d.basis().standardName() + " " + d.basis().standardVersion()),
        new Field("pack", "Compliance pack", d.pack().packId() + " " + d.pack().packVersion()),
        new Field("rules_runtime", "Version of the rules", d.version().rulesRuntime()),
        new Field("scope", "Scope", scopeSummary(d)),
        new Field("requirements", "Requirements", applicabilitySummary(d)),
        new Field(
            "created_at", "Created at", TIME.format(now.withOffsetSameInstant(ZoneOffset.UTC))),
        new Field("created_by", "Created by", person(d, me)));
  }

  /** An exclusion counts only once it was approved. */
  private static String scopeSummary(Data d) {
    long in = d.facts().scope().stream().filter(s -> !"out".equals(s.decision())).count();
    return in
        + " component(s) in scope, "
        + excluded(d, "accepted")
        + " out of scope, "
        + excluded(d, "pending")
        + " waiting for approval to be out of scope, "
        + excluded(d, "rejected")
        + " where that was refused";
  }

  private static long excluded(Data d, String state) {
    return d.facts().scope().stream()
        .filter(s -> "out".equals(s.decision()) && state.equals(s.approvalState()))
        .count();
  }

  private static String applicabilitySummary(Data d) {
    long applies = d.statuses().stream().filter(ReportBuilder::applies).count();
    long not = applicability(d, "not_applicable");
    return d.statuses().size()
        + " in all: "
        + applies
        + " apply, "
        + not
        + " do not apply, "
        + (d.statuses().size() - applies - not)
        + " not decided for good";
  }

  private static long applicability(Data d, String value) {
    return d.statuses().stream().filter(s -> value.equals(s.get("applicability"))).count();
  }

  private List<Map<String, String>> outdated(UUID versionId) {
    return guardrails.completionBlockers(versionId, 0, false).stream()
        .filter(b -> "GUARDRAIL_G12_EVIDENCE_OUTDATED".equals(b.get("code")))
        .toList();
  }

  private List<String> limitations(Data d) {
    List<String> all = new ArrayList<>();
    if (d.byAnAi().get()) {
      all.add(HAS_AI_TEXT);
    }
    all.add(
        "The report shows what was recorded when it was created. Later results need a new report.");
    all.add("A requirement without a finding is not thereby shown to be met.");
    all.add(
        "Uploaded evidence is checked for changes since it was handed in, not for who wrote it.");
    count(d, "not_assessed", "requirement(s) have not been assessed", all);
    count(d, "assessment_in_progress", "requirement(s) are still being assessed", all);
    List<String> blocked =
        d.statuses().stream()
            .filter(s -> "blocked".equals(s.get("testing")) || "blocked".equals(s.get("finding")))
            .map(ReportBuilder::id)
            .toList();
    if (!blocked.isEmpty()) {
      all.add("A test could not be done for: " + String.join(", ", blocked) + ".");
    }
    long undecided =
        applicability(d, "undetermined") + applicability(d, "not_applicable_pending_approval");
    if (undecided > 0) {
      all.add(undecided + " requirement(s) may or may not apply: nobody has decided for good.");
    }
    long open = excluded(d, "pending") + excluded(d, "rejected");
    if (open > 0) {
      all.add(open + " component(s) are proposed as out of scope without an approval.");
    }
    long waiting =
        d.statuses().stream()
            .filter(s -> Set.of("satisfied", "not_satisfied").contains(s.get("finding")))
            .filter(s -> s.get("humanAcceptance") == null)
            .count();
    if (waiting > 0) {
      all.add(waiting + " result(s) have not been accepted by a second person.");
    }
    long unread =
        d.evidence().stream()
            .filter(e -> !e.read())
            .map(EvidenceDirectory.Item::evidenceId)
            .distinct()
            .count();
    if (unread > 0) {
      all.add(unread + " accepted file(s) have not been read by anybody for a requirement.");
    }
    outdated(d.version().versionId()).forEach(b -> all.add(b.get("message") + "."));
    if (d.pack().defective()) {
      all.add("The compliance pack has a reported defect or was withdrawn; results may be wrong.");
    }
    return all;
  }

  private static void count(Data d, String finding, String text, List<String> all) {
    long n = d.statuses().stream().filter(s -> finding.equals(s.get("finding"))).count();
    if (n > 0) {
      all.add(n + " " + text + ".");
    }
  }

  // ---------- Sections ----------

  private Section section(Part part, Data d) {
    return switch (part.source()) {
      case GAP_SUMMARY -> facts(part, summary(d));
      case MANAGEMENT_SUMMARY -> managementSummary(part, d);
      case RESULTS -> results(part, d);
      case FINDINGS -> findings(part, d);
      case MEASURES -> measures(part, d);
      case APPLICABILITY -> applicability(part, d);
      case SCOPE -> scope(part, d);
      case EVIDENCE -> evidence(part, d);
      case TESTS -> tests(part, d);
    };
  }

  private static Section facts(Part part, List<Field> fields) {
    return new Section(part.sectionId(), part.title(), List.of(), fields, null, List.of());
  }

  private static Section table(
      Part part, List<Column> columns, List<List<String>> rows, String empty) {
    return new Section(
        part.sectionId(),
        part.title(),
        rows.isEmpty() ? List.of(empty) : List.of(),
        List.of(),
        rows.isEmpty() ? null : new Table(columns, rows),
        List.of());
  }

  private static List<Field> summary(Data d) {
    List<Field> fields = new ArrayList<>();
    fields.add(new Field("total", "Requirements", "" + d.statuses().size()));
    Map<String, Integer> results = new LinkedHashMap<>();
    d.statuses().forEach(s -> results.merge(Words.result(s), 1, Integer::sum));
    results.forEach((result, n) -> fields.add(new Field("result", result, "" + n)));
    Map<GapClass, Integer> gaps = gaps(d);
    fields.add(
        new Field("gaps", "Gaps", "" + gaps.values().stream().mapToInt(Integer::intValue).sum()));
    gaps.forEach((gap, n) ->
        fields.add(new Field("gap_" + gap.code(), "Gaps: " + Words.of(gap.code()), "" + n)));
    return fields;
  }

  private static Map<GapClass, Integer> gaps(Data d) {
    Map<GapClass, Integer> gaps = new LinkedHashMap<>();
    for (GapClass gap : GapClass.values()) {
      long n =
          d.statuses().stream().filter(s -> GapClass.of(s).filter(gap::equals).isPresent()).count();
      if (n > 0) {
        gaps.put(gap, (int) n);
      }
    }
    return gaps;
  }

  private Section managementSummary(Part part, Data d) {
    List<Field> fields = new ArrayList<>(summary(d));
    List<Reported> open = d.measures().stream().filter(m -> !closed(m)).toList();
    var today = java.time.LocalDate.now(ZoneOffset.UTC);
    fields.add(new Field("measures_open", "Open measures", "" + open.size()));
    fields.add(
        new Field(
            "measures_overdue",
            "Overdue measures",
            "" + open.stream().filter(m -> m.dueDate().isBefore(today)).count()));
    fields.add(
        new Field("measures_closed", "Closed measures", "" + (d.measures().size() - open.size())));
    List<List<String>> rows = new ArrayList<>();
    for (Map<String, Object> s : d.statuses()) {
      if ("not_satisfied".equals(s.get("finding"))) {
        Reported m = measure(d, id(s));
        rows.add(
            List.of(
                id(s),
                title(d, id(s)),
                Words.result(s),
                m == null ? "No measure yet" : Words.of(m.priority()),
                m == null || closed(m) ? "" : m.dueDate().toString()));
      }
    }
    return new Section(
        part.sectionId(),
        part.title(),
        rows.isEmpty() ? List.of("No requirement is recorded as not satisfied.") : List.of(),
        fields,
        rows.isEmpty()
            ? null
            : new Table(
                List.of(
                    new Column("requirement", "Requirement"),
                    new Column("title", "Title"),
                    new Column("result", "Result"),
                    new Column("priority", "Priority"),
                    new Column("due_date", "Due")),
                rows),
        List.of());
  }

  private Section results(Part part, Data d) {
    return table(
        part,
        List.of(
            new Column("requirement", "Requirement"),
            new Column("title", "Title"),
            new Column("applicability", "Applicability"),
            new Column("result", "Result"),
            new Column("review", "Accepted by")),
        d.statuses().stream()
            .map(s ->
                List.of(
                    id(s),
                    title(d, id(s)),
                    Words.of(String.valueOf(s.get("applicability"))),
                    Words.result(s),
                    acceptedBy(s) == null ? "" : person(d, acceptedBy(s))))
            .toList(),
        "The assessment has no requirements.");
  }

  private Section applicability(Part part, Data d) {
    return table(
        part,
        List.of(
            new Column("requirement", "Requirement"),
            new Column("title", "Title"),
            new Column("reference", "Reference"),
            new Column("critical", "Critical"),
            new Column("applicability", "Applicability"),
            new Column("reason", "Reason")),
        d.statuses().stream()
            .map(s ->
                List.of(
                    id(s),
                    title(d, id(s)),
                    reference(d, id(s)),
                    Boolean.TRUE.equals(s.get("critical")) ? "Yes" : "No",
                    Words.of(String.valueOf(s.get("applicability"))),
                    reason(d, d.reasons().get(id(s)))))
            .toList(),
        "The assessment has no requirements.");
  }

  private static String reason(Data d, Conclusion.Original reason) {
    return reason == null ? "" : written(d, reason.source(), reason.rationale());
  }

  private Section scope(Part part, Data d) {
    List<List<String>> rows = new ArrayList<>();
    for (ScopeDecision s : d.facts().scope()) {
      rows.add(
          List.of(
              name(s.componentRef()),
              s.categoryLabel() == null ? "Not stated" : name(s.categoryLabel()),
              Words.of(s.decision()),
              switch (s.approvalState()) {
                case "pending" -> "Waiting for approval";
                case "rejected" -> "Refused";
                case "accepted" -> "Approved";
                case "not_required" -> "Not needed";
                default -> throw new IllegalStateException("scope decision " + s.approvalState());
              },
              Words.of(s.source()),
              written(d, s.source(), s.justification())));
    }
    return table(
        part,
        List.of(
            new Column("component", "Component"),
            new Column("category", "Category"),
            new Column("decision", "Decision"),
            new Column("approval", "Approval"),
            new Column("source", "Written by"),
            new Column("reason", "Reason")),
        rows,
        "No scope decision is recorded.");
  }

  private Section evidence(Part part, Data d) {
    record Row(EvidenceDirectory.Item item, List<String> requirements) {}
    Map<UUID, Row> files = new LinkedHashMap<>();
    for (EvidenceDirectory.Item e : d.evidence()) {
      files
          .computeIfAbsent(e.evidenceId(), k -> new Row(e, new ArrayList<>()))
          .requirements()
          .add(e.requirementId());
    }
    return table(
        part,
        List.of(
            new Column("file", "File"),
            new Column("requirements", "Requirements"),
            new Column("received", "Received"),
            new Column("trust", "Kind"),
            new Column("sha256", "Checksum (SHA-256)")),
        files.values().stream()
            .map(r -> {
              d.fixed().add(r.item().sha256());
              return List.of(
                  name(r.item().fileName()),
                  String.join(", ", r.requirements().stream().distinct().sorted().toList()),
                  time(r.item().receivedAt()),
                  Words.of(r.item().trustLevel()),
                  r.item().sha256());
            })
            .toList(),
        "No accepted evidence.");
  }

  /** One item per gap with the 15 fields of FR-REP-02. */
  private Section findings(Part part, Data d) {
    Map<String, List<String>> expected = new HashMap<>();
    catalogue
        .evidenceDefinitions(d.version().packVersionId())
        .forEach(def -> {
          def.requirementIds()
              .forEach(r -> expected.computeIfAbsent(r, k -> new ArrayList<>()).add(def.title()));
        });
    Map<String, List<EvidenceDirectory.Item>> files =
        d.evidence().stream().collect(Collectors.groupingBy(EvidenceDirectory.Item::requirementId));
    List<Item> items = new ArrayList<>();
    for (Map<String, Object> s : d.statuses()) {
      GapClass gap = GapClass.of(s).orElse(null);
      if (gap != null) {
        items.add(finding(d, s, gap, expected, files.getOrDefault(id(s), List.of())));
      }
    }
    return new Section(
        part.sectionId(),
        part.title(),
        items.isEmpty() ? List.of("No gap is recorded.") : List.of(),
        List.of(),
        null,
        items);
  }

  private Item finding(
      Data d,
      Map<String, Object> s,
      GapClass gap,
      Map<String, List<String>> expected,
      List<EvidenceDirectory.Item> files) {
    String requirement = id(s);
    // One that no longer stands says nothing about the result beside it.
    Conclusion latest = d.conclusions().get(requirement);
    Conclusion conclusion =
        latest != null && latest.resultingValue().equals(s.get("finding")) ? latest : null;
    Reported m = measure(d, requirement);
    ReportedRequirement known = d.basis().requirements().get(requirement);
    Set<UUID> used = conclusion == null ? Set.of() : Set.copyOf(conclusion.evidenceIds());
    String evidenceText =
        files.stream()
            .map(e ->
                name(e.fileName())
                    + (used.contains(e.evidenceId()) ? "" : " (not named in the rationale)"))
            .distinct()
            .collect(joined(d));
    String closure = String.join("\n", expected.getOrDefault(requirement, List.of()));
    d.fixed().add(closure);
    String procedures = known == null ? "" : String.join(", ", known.procedureIds());
    String findingId = d.version().versionId() + ":" + requirement;
    d.fixed().add(findingId);
    return new Item(
        requirement + ": " + Words.of(gap.code()),
        List.of(
            new Field("finding_id", "Finding", findingId),
            new Field(
                "standard",
                "Standard",
                d.basis().standardName() + " " + d.basis().standardVersion()),
            new Field("requirement_id", "Requirement", requirement),
            new Field(
                "requirement_reference", "Reference in the standard", reference(d, requirement)),
            new Field("testing_procedures", "Testing procedures", Words.orNone(procedures)),
            new Field(
                "affected_components",
                "Affected components",
                m == null
                    ? Words.NONE
                    : m.affectedComponents().stream().map(this::name).collect(joined(d))),
            new Field("evidence", "Evidence", Words.orNone(evidenceText)),
            new Field("rationale", "Rationale", rationale(d, latest, conclusion)),
            new Field("status", "Result", Words.result(s) + " (" + Words.of(gap.code()) + ")"),
            new Field(
                "security_impact", "Security impact", m == null ? Words.NONE : m.securityImpact()),
            new Field(
                "recommendation",
                "Recommendation",
                m == null ? "No measure has been planned" : m.recommendation()),
            new Field("closure_evidence", "Evidence needed to close it", Words.orNone(closure)),
            new Field("retest", "Test again", retest(m, procedures)),
            new Field("human_review", "Review by a second person", review(d, s)),
            new Field(
                "assessed_at",
                "Assessed at",
                conclusion == null
                    ? latest == null ? "Not assessed yet" : "The earlier result no longer counts"
                    : time(conclusion.createdAt()))));
  }

  /** The reasons for the present result, who wrote them, and what was proposed but not allowed. */
  private static String rationale(Data d, Conclusion latest, Conclusion standing) {
    if (latest == null) {
      return "Nobody has recorded a conclusion yet";
    }
    if (standing == null) {
      return "The earlier conclusion no longer counts. Nobody has recorded a new one yet.";
    }
    String text = written(d, standing.source(), standing.rationale());
    if (standing.original() != null) {
      text =
          written(d, standing.original().source(), standing.original().rationale())
              + "\nReviewer: "
              + standing.rationale();
    }
    return standing.proposedValue().equals(standing.resultingValue())
        ? text
        : text
            + "\nProposed was: "
            + Words.of(standing.proposedValue())
            + ". The rules do not allow that yet, so it is not the result.";
  }

  /** Each test with the requirements it comes from and its 14 attributes (FR-STP-01, FR-STP-02). */
  private Section tests(Part part, Data d) {
    List<Item> items = new ArrayList<>();
    for (RequiredTests.StatedTest t : tests.all(d.version())) {
      List<Field> fields = new ArrayList<>();
      fields.add(
          new Field(
              "requirements", "Requirements it is for", String.join(", ", t.requirementIds())));
      fields.add(new Field("state", "State", STATES.getOrDefault(t.state(), "Unknown")));
      for (RequiredTests.Attribute a : t.attributes()) {
        String text =
            a.values().stream()
                .map(v -> CODES.contains(a.name()) ? Words.of(v) : v)
                .collect(joined(d));
        fields.add(
            new Field(
                a.name(),
                Words.of(a.name()),
                "existing_coverage".equals(a.name()) && a.values().contains("none_by_platform")
                    ? NOT_COVERED
                    : text.isBlank() ? "Unknown" : text));
      }
      items.add(new Item(t.testId(), fields));
    }
    return new Section(
        part.sectionId(),
        part.title(),
        List.of(items.isEmpty() ? "The standard asks for no security test." : TESTS_NOTE),
        List.of(),
        null,
        items);
  }

  /** Says so where an AI wrote the text, and remembers that the report holds one. */
  private static String written(Data d, String source, String text) {
    if (!"ai".equals(source)) {
      return text;
    }
    d.byAnAi().set(true);
    return "Written by AI: " + text;
  }

  private Section measures(Part part, Data d) {
    List<Item> items = new ArrayList<>();
    Map<UUID, String> names =
        d.evidence().stream()
            .collect(
                Collectors.toMap(
                    EvidenceDirectory.Item::evidenceId, e -> name(e.fileName()), (a, b) -> a));
    for (Reported m : d.measures()) {
      ReportedRequirement known = d.basis().requirements().get(m.requirementId());
      d.fixed().add(m.remediationId().toString());
      items.add(
          new Item(
              m.requirementId() + ": " + title(d, m.requirementId()),
              List.of(
                  new Field("measure_id", "Measure", m.remediationId().toString()),
                  new Field("gap", "Gap", Words.of(m.gapClass())),
                  new Field(
                      "status",
                      "State",
                      Words.of(m.status())
                          + (m.proofWithdrawn()
                              ? "; its proof was withdrawn, so this repair no longer counts"
                              : "")),
                  new Field("priority", "Priority", Words.of(m.priority())),
                  new Field("responsible", "Responsible", person(d, m.ownerUserId())),
                  new Field("due_date", "Due", m.dueDate().toString()),
                  new Field("recommendation", "What has to be done", m.recommendation()),
                  new Field("security_impact", "Security impact", m.securityImpact()),
                  new Field(
                      "affected_components",
                      "Affected components",
                      m.affectedComponents().stream().map(this::name).collect(joined(d))),
                  new Field(
                      "retest",
                      "Test again",
                      retest(m, known == null ? "" : String.join(", ", known.procedureIds()))),
                  new Field(
                      "proof",
                      "Proof",
                      Words.orNone(
                          m.proof().stream()
                              .map(p -> names.getOrDefault(p, p.toString()))
                              .collect(joined(d)))),
                  new Field("opened_at", "Opened at", time(m.openedAt())),
                  new Field(
                      "closed_at",
                      "Closed at",
                      m.closedAt() == null ? "Not closed" : time(m.closedAt())))));
    }
    List<String> unplanned =
        d.statuses().stream()
            .filter(s -> GapClass.of(s).filter(GapClass::fixable).isPresent())
            .map(ReportBuilder::id)
            .filter(r ->
                d.measures().stream().noneMatch(m -> m.requirementId().equals(r) && !closed(m)))
            .toList();
    List<String> notes = new ArrayList<>();
    if (items.isEmpty()) {
      notes.add("No measure is recorded.");
    }
    if (!unplanned.isEmpty()) {
      notes.add("Gaps without an open measure: " + String.join(", ", unplanned));
    }
    return new Section(part.sectionId(), part.title(), notes, List.of(), null, items);
  }

  // ---------- Values ----------

  private static String retest(Reported m, String procedures) {
    if (m == null) {
      return "Not decided";
    }
    if (!m.retestRequired()) {
      return "No";
    }
    return procedures.isEmpty() ? "Yes" : "Yes: " + procedures;
  }

  private String review(Data d, Map<String, Object> s) {
    UUID by = acceptedBy(s);
    if (by == null) {
      return "Not accepted by a second person";
    }
    String at = String.valueOf(((Map<?, ?>) s.get("humanAcceptance")).get("acceptedAt"));
    return "Accepted by " + person(d, by) + ", " + time(OffsetDateTime.parse(at));
  }

  private static UUID acceptedBy(Map<String, Object> s) {
    return s.get("humanAcceptance") instanceof Map<?, ?> accepted
        ? UUID.fromString(String.valueOf(accepted.get("acceptedBy")))
        : null;
  }

  /** The open measure of a requirement, otherwise the one closed last. */
  private static Reported measure(Data d, String requirement) {
    Reported found = null;
    for (Reported m : d.measures()) {
      if (m.requirementId().equals(requirement)
          && (found == null
              || !closed(m)
              || (closed(found) && m.closedAt().isAfter(found.closedAt())))) {
        found = m;
      }
    }
    return found;
  }

  private static boolean closed(Reported m) {
    return "closed".equals(m.status());
  }

  private static boolean applies(Map<String, Object> s) {
    return Set.of("applicable", "conditionally_applicable").contains(s.get("applicability"));
  }

  private static String id(Map<String, Object> s) {
    return String.valueOf(s.get("requirementId"));
  }

  private static String title(Data d, String requirement) {
    ReportedRequirement known = d.basis().requirements().get(requirement);
    return known == null ? "" : known.title();
  }

  private static String reference(Data d, String requirement) {
    ReportedRequirement known = d.basis().requirements().get(requirement);
    return known == null ? Words.NONE : Words.orNone(known.reference());
  }

  private String person(Data d, UUID user) {
    return name(d.people().getOrDefault(user, "A former member"));
  }

  private static String time(OffsetDateTime at) {
    return TIME.format(at.withOffsetSameInstant(ZoneOffset.UTC));
  }

  // ---------- Wording (FR-REP-06) ----------

  /**
   * One entry per line. Each was checked by itself ({@link #name}) or is an identifier, and here
   * all of them together. The usual check of a whole text would find a card number in the digits of
   * several network addresses, so the result is not checked again.
   */
  private Collector<String, ?, String> joined(Data d) {
    return Collectors.collectingAndThen(
        Collectors.toList(),
        entries -> {
          String safe =
              guardrails.entries(entries).isEmpty() ? String.join("\n", entries) : NAME_WITHHELD;
          d.fixed().add(safe);
          return safe;
        });
  }

  /** A name people chose elsewhere; one that a report must not repeat does not stop the report. */
  private String name(String text) {
    return guardrails.freeText(text).isEmpty() ? text : NAME_WITHHELD;
  }

  /** The restricted words once more over the whole report, whatever it was made from. */
  private void requireWording(ReportContent content, Collection<String> fixed) {
    List<Map<String, String>> violations = new ArrayList<>();
    for (String text : texts(content)) {
      if (!fixed.contains(text)) {
        violations.addAll(guardrails.freeText(text));
      }
    }
    if (!violations.isEmpty()) {
      throw ApiException.rejected(
          "The report contains wording it must not use", violations.stream().distinct().toList());
    }
  }

  /** What is checked and stored is what people see; empty lines only fill pages. */
  private static String visible(String text) {
    return VisibleText.of(text).replaceAll("\n(?: *\n){2,}", "\n\n");
  }

  /**
   * Also without data that must not be stored: a text from before the stricter rules (A5) loses
   * that part here, instead of making every new report impossible. Fixed texts, such as
   * fingerprints, stay.
   */
  private static String shown(String text, Set<String> fixed) {
    String visible = visible(text);
    return fixed.contains(visible) ? visible : DlpRuleset.packaged().storable(visible);
  }

  private static List<String> shown(List<String> all, Set<String> fixed) {
    return all.stream().map(t -> shown(t, fixed)).toList();
  }

  private static List<Field> shownFields(List<Field> all, Set<String> fixed) {
    return all.stream().map(f -> new Field(f.name(), f.label(), shown(f.value(), fixed))).toList();
  }

  private static ReportContent shown(ReportContent c, Set<String> fixed) {
    return new ReportContent(
        c.schemaVersion(),
        c.reportType(),
        shown(c.title(), fixed),
        c.templateId(),
        c.createdAt(),
        shownFields(c.about(), fixed),
        c.sections().stream()
            .map(s ->
                new Section(
                    s.sectionId(),
                    shown(s.title(), fixed),
                    shown(s.notes(), fixed),
                    shownFields(s.fields(), fixed),
                    s.table() == null
                        ? null
                        : new Table(
                            s.table().columns(),
                            s.table().rows().stream().map(row -> shown(row, fixed)).toList()),
                    s.items().stream()
                        .map(i -> new Item(shown(i.title(), fixed), shownFields(i.fields(), fixed)))
                        .toList()))
            .toList(),
        shown(c.limitations(), fixed));
  }

  private static List<String> texts(ReportContent content) {
    List<String> all = new ArrayList<>(content.limitations());
    all.add(content.title());
    content.about().forEach(f -> all.add(f.value()));
    for (Section s : content.sections()) {
      all.add(s.title());
      all.addAll(s.notes());
      s.fields().forEach(f -> all.add(f.value()));
      if (s.table() != null) {
        s.table().rows().forEach(all::addAll);
      }
      s.items()
          .forEach(i -> {
            all.add(i.title());
            i.fields().forEach(f -> all.add(f.value()));
          });
    }
    return all;
  }
}
