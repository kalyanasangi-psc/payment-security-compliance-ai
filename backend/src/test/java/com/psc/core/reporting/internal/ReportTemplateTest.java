package com.psc.core.reporting.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.web.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

/** What a compliance pack may not decide with a template of its own. */
class ReportTemplateTest {

  private static ReportTemplate of(ReportTemplate.Type type, String sectionId, String source) {
    String template =
        """
        {"templateId": "own", "reportType": "%s", "formats": ["pdf"],
         "officialTemplate": {"isOfficial": false},
         "sections": [{"sectionId": "%s", "title": {"en": "Own"}, "dataSource": "%s"}]}
        """
            .formatted(type.code(), sectionId, source);
    return ReportTemplate.choose(type, List.of(JsonMapper.shared().readTree(template)));
  }

  /** Fewer people see the tests, and that is decided by the type of the report (TM-79). */
  @ParameterizedTest
  @CsvSource({
    "COMPLIANCE_GAP_ASSESSMENT, own, tests",
    "EXECUTIVE_MANAGEMENT, own, tests",
    "COMPLIANCE_GAP_ASSESSMENT, platform.ai-text, results",
    "SECURITY_TEST_REQUIREMENT, platform.other, tests",
    "SECURITY_TEST_REQUIREMENT, own, results"
  })
  void isRefused(ReportTemplate.Type type, String sectionId, String source) {
    assertThatThrownBy(() -> of(type, sectionId, source))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("template cannot be used");
  }

  @Test
  void theTestsBelongToTheirOwnReport() {
    assertThat(of(ReportTemplate.Type.SECURITY_TEST_REQUIREMENT, "own", "tests").parts())
        .hasSize(1);
  }
}
