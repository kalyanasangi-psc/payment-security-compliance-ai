package com.psc.core.architecture.internal;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The parts of an architecture version, named as in {@code customer-architecture.schema.json}. */
public record Model(
    List<Element> elements,
    List<Relationship> relationships,
    List<DataFlow> dataFlows,
    List<TrustBoundary> trustBoundaries) {

  public static final Set<String> ELEMENT_TYPES =
      Set.of(
          "business_function",
          "payment_function",
          "application",
          "service",
          "api",
          "database",
          "mobile_application",
          "sdk",
          "cloud_resource",
          "network_component",
          "hsm",
          "secure_element",
          "cryptographic_component",
          "external_system",
          "third_party_service_provider",
          "deployment_environment");

  public static final Set<String> RELATIONSHIP_TYPES =
      Set.of(
          "depends_on",
          "communicates_with",
          "authenticates_to",
          "cryptographic_dependency",
          "security_impacting",
          "hosted_on",
          "managed_by");

  public static final Set<String> FLOW_KINDS = Set.of("payment", "sensitive");

  /** Kinds of data; the data itself is never recorded. */
  public static final Set<String> DATA_TYPES =
      Set.of(
          "pan",
          "truncated_pan",
          "sad",
          "pin_block",
          "cryptographic_key",
          "token",
          "personal_data",
          "credentials",
          "other");

  /** Where a fact comes from: who or what said it. */
  public record Source(String kind, String ref) {}

  /** What is known about a part, by whom it was said and how sure it is. */
  public record Fact(String key, Object value, String label, List<Source> sources) {

    /** A person says that a part is there as recorded. */
    static List<Fact> declared(String userId) {
      return List.of(
          new Fact(
              "recorded",
              true,
              "customer_declaration",
              List.of(new Source("customer_confirmation", userId))));
    }

    /** The AI read in a message or in evidence that a part is there. */
    static List<Fact> inferred(UUID runId, Source readIn) {
      return List.of(
          new Fact(
              "recorded",
              true,
              "ai_inference",
              List.of(new Source("ai_inference_run", runId.toString()), readIn)));
    }
  }

  /** A part of a version. */
  public sealed interface Part permits Element, Relationship, DataFlow, TrustBoundary {

    String id();

    /** What is compared between versions: everything except where it comes from. */
    Map<String, Object> content();

    List<Fact> facts();
  }

  /** A component. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Element(
      String elementId, String type, String name, String componentVersion, List<Fact> facts)
      implements Part {

    @Override
    public String id() {
      return elementId;
    }

    @Override
    public Map<String, Object> content() {
      Map<String, Object> content = new java.util.LinkedHashMap<>();
      content.put("type", type);
      content.put("name", name);
      if (componentVersion != null) {
        content.put("componentVersion", componentVersion);
      }
      return content;
    }
  }

  /** How one component relates to another. */
  public record Relationship(
      String relationshipId, String from, String to, String type, List<Fact> facts)
      implements Part {

    @Override
    public String id() {
      return relationshipId;
    }

    @Override
    public Map<String, Object> content() {
      return Map.of("from", from, "to", to, "type", type);
    }
  }

  /** The way kinds of data take through components. */
  public record DataFlow(
      String flowId, String kind, List<String> dataTypes, List<String> path, List<Fact> facts)
      implements Part {

    @Override
    public String id() {
      return flowId;
    }

    @Override
    public Map<String, Object> content() {
      return Map.of("kind", kind, "dataTypes", dataTypes, "path", path);
    }
  }

  /** Components inside one trust boundary. */
  public record TrustBoundary(
      String boundaryId, String name, List<String> members, List<Fact> facts) implements Part {

    @Override
    public String id() {
      return boundaryId;
    }

    @Override
    public Map<String, Object> content() {
      return Map.of("name", name, "members", members);
    }
  }
}
