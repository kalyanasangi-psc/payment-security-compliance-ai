package com.psc.core.reporting.internal;

import com.psc.core.shared.web.ApiException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * Which sections a report has: the pack's template for the type, or the platform's standard one. An
 * official template is not used (FR-REP-05: needs confirmed rights and an assessor's workflow).
 */
record ReportTemplate(Type type, String templateId, List<String> formats, List<Part> parts) {

  static final List<String> FORMATS = List.of("pdf", "xlsx", "json");

  ReportTemplate {
    formats = List.copyOf(formats);
    parts = List.copyOf(parts);
  }

  record Part(String sectionId, String title, Source source) {}

  /** Where a section's data comes from; the values of {@code dataSource} in the schema. */
  enum Source {
    GAP_SUMMARY("Summary"),
    MANAGEMENT_SUMMARY("Summary"),
    RESULTS("Results of all requirements"),
    FINDINGS("Gaps"),
    MEASURES("Measures"),
    APPLICABILITY("Applicability of all requirements"),
    SCOPE("Scope decisions"),
    EVIDENCE("Evidence"),
    TESTS("Security tests the standard asks for");

    private final String title;

    Source(String title) {
      this.title = title;
    }

    static Optional<Source> of(String code) {
      return Arrays.stream(values())
          .filter(s -> s.name().toLowerCase(Locale.ROOT).equals(code))
          .findFirst();
    }
  }

  enum Type {
    COMPLIANCE_GAP_ASSESSMENT(
        "Gap assessment", Source.GAP_SUMMARY, Source.RESULTS, Source.FINDINGS, Source.EVIDENCE),
    REMEDIATION_PLAN("Remediation plan", Source.MEASURES),
    REQUIREMENT_APPLICABILITY_MATRIX("Applicability matrix", Source.APPLICABILITY),
    SCOPE_ASSESSMENT("Scope", Source.SCOPE),
    SECURITY_TEST_REQUIREMENT("Security test requirements", Source.TESTS),
    EXECUTIVE_MANAGEMENT("Management summary", Source.MANAGEMENT_SUMMARY, Source.SCOPE);

    private final String title;
    private final List<Source> standard;

    Type(String title, Source... standard) {
      this.title = title;
      this.standard = List.of(standard);
    }

    String title() {
      return title;
    }

    String code() {
      return name().toLowerCase(Locale.ROOT);
    }

    static Optional<Type> of(String code) {
      return Arrays.stream(values()).filter(t -> t.code().equals(code)).findFirst();
    }
  }

  static ReportTemplate choose(Type type, List<JsonNode> ofPack) {
    return ofPack.stream()
        .filter(t -> type.code().equals(t.path("reportType").asString("")))
        .filter(t -> !t.path("officialTemplate").path("isOfficial").asBoolean(true))
        .findFirst()
        .map(t -> read(type, t))
        .orElseGet(() ->
            new ReportTemplate(
                type,
                "platform-" + type.code(),
                FORMATS,
                type.standard.stream()
                    .map(s -> new Part(s.name().toLowerCase(Locale.ROOT), s.title, s))
                    .toList()));
  }

  private static ReportTemplate read(Type type, JsonNode template) {
    List<String> formats =
        template
            .path("formats")
            .valueStream()
            .map(JsonNode::asString)
            .filter(FORMATS::contains)
            .toList();
    if (formats.isEmpty()) {
      throw unsupported();
    }
    List<Part> parts =
        template
            .path("sections")
            .valueStream()
            .map(s ->
                new Part(
                    s.path("sectionId").asString(),
                    s.path("title").path("en").asString(s.path("sectionId").asString()),
                    Source.of(s.path("dataSource").asString(""))
                        .orElseThrow(ReportTemplate::unsupported)))
            .toList();
    // The tests are shown to fewer people than other results, and a name of the platform says who
    // wrote a section: a pack changes neither.
    if (parts.stream()
            .anyMatch(p ->
                p.source() == Source.TESTS && type != Type.SECURITY_TEST_REQUIREMENT
                    || p.sectionId().startsWith("platform."))
        || type == Type.SECURITY_TEST_REQUIREMENT
            && parts.stream().noneMatch(p -> p.source() == Source.TESTS)) {
      throw unsupported();
    }
    return new ReportTemplate(type, template.path("templateId").asString(), formats, parts);
  }

  private static ApiException unsupported() {
    return ApiException.conflict(
        "REPORT_TEMPLATE_UNSUPPORTED", "The compliance pack's report template cannot be used");
  }
}
