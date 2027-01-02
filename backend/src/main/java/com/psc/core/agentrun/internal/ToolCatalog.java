package com.psc.core.agentrun.internal;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The agent tool contract ({@code agent-tools.json}, packaged unchanged from {@code
 * documentation/architecture/api}): permissions, AI-callability, per-run limits, availability and
 * the input schemas Core validates against. Start-up fails when the contract is missing or a tool
 * Core implements has a schema the validator does not support, or when the contract and the
 * implemented tool set disagree.
 */
@Component
class ToolCatalog {

  static final String RESOURCE = "agentrun/agent-tools.json";

  /** Tools Core serves in 1.6a (INTERNAL_TOOL_CONTRACTS.md, availability "implemented"). */
  static final Set<String> IMPLEMENTED =
      Set.of(
          "get_requirement",
          "get_applicable_requirements",
          "get_evidence",
          "search_customer_documents",
          "search_authoritative_knowledge",
          "validate_compliance_rule",
          "propose_applicability",
          "propose_scope_decision",
          "save_draft_finding",
          "save_answer_suggestion",
          "propose_remediation",
          "propose_verification_result",
          "request_human_review",
          "get_chat_messages",
          "get_customer_facts",
          "save_customer_facts",
          "propose_architecture_version",
          "ask_clarification",
          "get_planning_basis",
          "get_report_basis",
          "submit_report_narrative",
          "propose_evidence_requirements",
          "create_security_test_plan",
          "post_assistant_message",
          "complete_run");

  /** One tool of the contract. */
  record Tool(
      String name,
      String category,
      String permission,
      boolean aiCallable,
      Integer perRunLimit,
      boolean implemented,
      Optional<InputSchema> input) {

    /** Tools whose calls change state: their successful results are kept for idempotent replay. */
    boolean stateChanging() {
      return !"read".equals(category);
    }
  }

  private final Map<String, Tool> tools;
  private final InputSchema modelCall;

  ToolCatalog(JsonMapper json) {
    JsonNode root;
    try (InputStream in = ToolCatalog.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("agent tool contract " + RESOURCE + " is missing");
      }
      root = json.readTree(in);
    } catch (IOException e) {
      throw new IllegalStateException("cannot read the agent tool contract", e);
    }
    Map<String, Tool> byName = new LinkedHashMap<>();
    for (JsonNode t : root.path("tools")) {
      String name = t.path("name").asString();
      List<String> permissions =
          t.path("permissions").valueStream().map(JsonNode::asString).toList();
      if (permissions.size() != 1) {
        throw new IllegalStateException("tool " + name + " must have exactly one permission");
      }
      boolean implemented = "implemented".equals(t.path("availability").asString());
      if (implemented != IMPLEMENTED.contains(name)) {
        throw new IllegalStateException("tool " + name + " availability disagrees with Core");
      }
      boolean aiCallable = t.path("aiCallable").asBoolean(false);
      if (!aiCallable && implemented) {
        throw new IllegalStateException("tool " + name + " is implemented but not AI-callable");
      }
      JsonNode limit = t.path("perRunLimit");
      byName.put(
          name,
          new Tool(
              name,
              t.path("category").asString(),
              permissions.get(0),
              aiCallable && !Graph.NEVER.contains(permissions.get(0)),
              limit.isIntegralNumber() ? limit.intValue() : null,
              implemented,
              implemented ? Optional.of(InputSchema.of(t.path("inputSchema"))) : Optional.empty()));
    }
    if (!byName.keySet().containsAll(IMPLEMENTED)) {
      throw new IllegalStateException("the agent tool contract lacks an implemented tool");
    }
    this.tools = Collections.unmodifiableMap(byName);
    this.modelCall = InputSchema.of(root.path("control").path("record_ai_call"));
  }

  /** The body of {@code record_ai_call}, a call of the AI service itself and not a tool. */
  InputSchema modelCall() {
    return modelCall;
  }

  Optional<Tool> tool(String name) {
    return Optional.ofNullable(tools.get(name));
  }

  /** The tools a token for {@code graph} carries: AI-callable and permitted by its scopes. */
  List<String> toolsFor(Graph graph) {
    return tools.values().stream()
        .filter(Tool::aiCallable)
        .filter(t -> graph.grants(t.permission()))
        .map(Tool::name)
        .sorted()
        .toList();
  }

  /** True when {@code graph}'s scopes permit the tool (second, independent check). */
  boolean permits(Graph graph, String tool) {
    Tool t = tools.get(tool);
    return t != null && t.aiCallable() && graph.grants(t.permission());
  }
}
