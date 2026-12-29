package com.psc.core.agentrun.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tool contract as Core loads it: the versioned graph scope table yields exactly these tool
 * lists (a change here is a reviewed contract change), core-only tools are in none, and the input
 * validator fails closed.
 */
class ToolCatalogTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final ToolCatalog catalog = new ToolCatalog(JSON);

  @Test
  void scopeTableVersionThreeYieldsTheseTools() {
    assertThat(Graph.SCOPE_TABLE_VERSION).isEqualTo("3");
    assertThat(catalog.toolsFor(Graph.SCOPING_APPLICABILITY))
        .containsExactlyInAnyOrder(
            "ask_clarification",
            "complete_run",
            "get_applicable_requirements",
            "get_customer_architecture",
            "get_customer_environment_profile",
            "get_customer_facts",
            "get_requirement",
            "post_assistant_message",
            "propose_applicability",
            "propose_scope_decision",
            "search_authoritative_knowledge",
            "search_customer_documents",
            "validate_compliance_rule",
            "validate_test_coverage");
    for (Graph graph : Graph.values()) {
      List<String> tools = catalog.toolsFor(graph);
      assertThat(tools).as(graph.code()).contains("complete_run").isSorted();
      assertThat(tools)
          .as(graph.code())
          .doesNotContain("submit_security_test", "cancel_security_test");
    }
    assertThat(catalog.toolsFor(Graph.VERIFICATION))
        .containsExactlyInAnyOrder(
            "complete_run",
            "get_applicable_requirements",
            "get_customer_environment_profile",
            "get_evidence",
            "get_requirement",
            "get_aws_inventory",
            "get_api_gateway_config",
            "get_cloudtrail_config",
            "get_code_analysis_findings",
            "get_iam_policies",
            "get_jenkins_pipeline_config",
            "get_s3_security_config",
            "get_sbom_report",
            "get_security_group_rules",
            "get_vulnerability_report",
            "propose_verification_result",
            "validate_compliance_rule",
            "validate_test_coverage");
  }

  @Test
  void theInputValidatorFailsClosed() {
    JsonNode unsupported =
        JSON.readTree(
            "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"oneOf\":[]}},"
                + "\"additionalProperties\":false}");
    assertThatThrownBy(() -> InputSchema.of(unsupported)).isInstanceOf(IllegalStateException.class);
    JsonNode open = JSON.readTree("{\"type\":\"object\",\"properties\":{}}");
    assertThatThrownBy(() -> InputSchema.of(open)).isInstanceOf(IllegalStateException.class);

    InputSchema propose = catalog.tool("propose_applicability").orElseThrow().input().orElseThrow();
    assertThat(
            propose.validate(
                JSON.readTree(
                    "{\"requirementId\":\"SDS-1.1\",\"status\":\"applicable\","
                        + "\"justification\":\"Stores the data\",\"citations\":"
                        + "[{\"kind\":\"catalogue\",\"ref\":\"SDS-1.1\"}]}")))
        .isEmpty();
    assertThat(
            propose.validate(
                JSON.readTree(
                    "{\"requirementId\":\"https://evil.example/x\",\"status\":\"applicable\","
                        + "\"justification\":\"x\",\"citations\":[],\"tenantId\":\"t\"}")))
        .contains("/requirementId: pattern", ": additionalProperties");
    assertThat(
            propose.validate(
                JSON.readTree(
                    "{\"requirementId\":\"arn:aws:s3:::bucket\",\"status\":\"maybe\","
                        + "\"justification\":\"\",\"citations\":[]}")))
        .contains("/requirementId: pattern", "/status: enum", "/justification: minLength");
  }
}
