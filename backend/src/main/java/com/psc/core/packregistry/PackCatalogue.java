package com.psc.core.packregistry;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Public read API of the pack registry for other modules. Pack data is platform-wide; entitlement
 * is checked against the active tenant (RLS on {@code pack_entitlement}).
 */
public interface PackCatalogue {

  /** An installed pack version. */
  record PackVersion(
      UUID versionId,
      String packId,
      String packVersion,
      String state,
      boolean underAdvisory,
      String rulesRuntimeRange) {

    /** Under advisory or withdrawn: blocks completion and new pins (FR-PACK-10). */
    public boolean defective() {
      return underAdvisory || "advisory".equals(state) || "withdrawn".equals(state);
    }
  }

  /** An installed rule version with its full definition (pack data, not tenant data). */
  record Rule(
      UUID ruleVersionId,
      String ruleId,
      String ruleType,
      JsonNode definition,
      String ruleVersion) {}

  /** A testing procedure of a requirement. */
  record Procedure(String procedureId, List<String> procedureTypes) {

    public Procedure {
      procedureTypes = List.copyOf(procedureTypes);
    }
  }

  /**
   * A catalogue requirement's structure (no normative text: text is served only where the pack's
   * licence permits, through the knowledge store of a later increment).
   */
  record Requirement(
      String requirementId,
      String parentId,
      int level,
      String shortTitle,
      boolean critical,
      boolean assessable,
      List<Procedure> procedures) {

    public Requirement {
      procedures = List.copyOf(procedures);
    }
  }

  /** A question about evidence; {@code type} is {@code boolean} or {@code integer}. */
  record Question(String fact, String type, String text) {}

  /**
   * Every entry of the list {@code items} whose {@code name} contains one of the words has a {@code
   * state} that counts as passed.
   */
  record EveryPassed(
      String items, String name, List<String> contains, String state, List<String> passed) {

    public EveryPassed {
      contains = List.copyOf(contains);
      passed = List.copyOf(passed);
    }
  }

  /** Which collected value answers a question: a field, or {@code every}; the other is null. */
  record CollectedAnswer(String fact, String field, EveryPassed every) {}

  /** What a collected file of this provider and capability answers. */
  record CollectorMapping(String provider, String capability, List<CollectedAnswer> answers) {

    public CollectorMapping {
      answers = List.copyOf(answers);
    }
  }

  /**
   * Evidence a pack asks for; {@code requirementIds} are requirements of its catalogue. {@code
   * factKey} names it in rules and is null without {@code questions}. Only evidence from one of the
   * {@code acceptableSources} answers its questions.
   *
   * @param testingProcedureIds the procedures it serves, of any requirement of the catalogue
   * @param collectionMethods some of the seven ways of FR-EVP-02
   * @param reviewRequired whether a person has to review it; null when the pack does not say
   */
  record EvidenceDefinition(
      String definitionId,
      String factKey,
      String title,
      List<String> requirementIds,
      String evidenceType,
      String frequency,
      int validityDays,
      List<Question> questions,
      List<String> acceptableSources,
      List<CollectorMapping> mappings,
      List<String> testingProcedureIds,
      List<String> targetComponentTypes,
      List<String> collectionMethods,
      String coverage,
      Boolean reviewRequired,
      String reviewerRole) {

    /** The source of a file that a person uploads. */
    public static final String UPLOAD = "manual_export";

    /** The source of a result of a security test of this platform. */
    public static final String SECURITY_TEST = "security_test";

    public EvidenceDefinition {
      questions = List.copyOf(questions);
      requirementIds = List.copyOf(requirementIds);
      acceptableSources = List.copyOf(acceptableSources);
      mappings = List.copyOf(mappings);
      testingProcedureIds = List.copyOf(testingProcedureIds);
      targetComponentTypes = List.copyOf(targetComponentTypes);
      collectionMethods = List.copyOf(collectionMethods);
    }

    /** The same for these requirements only. */
    public EvidenceDefinition withRequirements(List<String> ids) {
      return new EvidenceDefinition(
          definitionId,
          factKey,
          title,
          ids,
          evidenceType,
          frequency,
          validityDays,
          questions,
          acceptableSources,
          mappings,
          testingProcedureIds,
          targetComponentTypes,
          collectionMethods,
          coverage,
          reviewRequired,
          reviewerRole);
    }

    /** Whether evidence read from the provider, or uploaded if it is null, is accepted. */
    public boolean accepts(String provider) {
      return acceptableSources.contains(provider == null ? UPLOAD : provider);
    }
  }

  /** How a report names a requirement: where the standard says it, and how it is tested. */
  record ReportedRequirement(String title, String reference, List<String> procedureIds) {

    public ReportedRequirement {
      procedureIds = List.copyOf(procedureIds);
    }
  }

  /**
   * What a report needs from a pack version: names, references and the pack's report templates
   * ({@code report-template.schema.json}). Never the text of the standard.
   */
  record ReportBasis(
      String standardName,
      String standardVersion,
      Map<String, ReportedRequirement> requirements,
      List<JsonNode> templates) {

    public ReportBasis {
      requirements =
          java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(requirements));
      templates = List.copyOf(templates);
    }
  }

  /** Of a verified pack version; requirements in the order of the catalogue. */
  ReportBasis reportBasis(UUID packVersionId);

  /**
   * What a pack asks about an environment and its components for its scope and applicability rules;
   * {@code fact} is the full name, for example {@code environment.stores_data}.
   */
  record DiscoveryQuestions(String componentsQuestion, List<Question> questions) {

    public DiscoveryQuestions {
      questions = List.copyOf(questions);
    }
  }

  /** Of a verified pack version; without questions for a pack that asks nothing. */
  DiscoveryQuestions discovery(UUID packVersionId);

  /** Every rule of a verified pack version of this type, in rule id order. */
  List<Rule> rulesOfType(UUID packVersionId, String ruleType);

  /** Whether the licence of a verified pack version permits its full text to be shown. */
  boolean fullTextPermitted(UUID packVersionId);

  /** A way to run a test; {@code maxRequestsPerSecond} is 0 where the pack sets none. */
  record TestProfile(String profileId, boolean intrusive, int maxRequestsPerSecond) {}

  /** What a test needs, in the pack's own codes and words; empty where the pack does not say. */
  record TestConditions(
      String networkPerspective,
      String credentials,
      List<String> prerequisites,
      String automationFeasibility,
      List<String> testerQualifications,
      List<String> approvals,
      String laboratoryInvolvement,
      String retesting) {

    public TestConditions {
      prerequisites = List.copyOf(prerequisites);
      testerQualifications = List.copyOf(testerQualifications);
      approvals = List.copyOf(approvals);
    }
  }

  /** A security test the pack asks for ({@code security-test-definition.schema.json}). */
  record TestDefinition(
      String testId,
      List<String> requirementIds,
      String objective,
      String methodology,
      List<String> tools,
      List<TestProfile> profiles,
      String safetyClass,
      String frequency,
      String limitations,
      TestConditions conditions) {

    public TestDefinition {
      requirementIds = List.copyOf(requirementIds);
      tools = List.copyOf(tools);
      profiles = List.copyOf(profiles);
    }
  }

  /** The tests a verified pack version asks for, in the pack's order. */
  List<TestDefinition> testDefinitions(UUID packVersionId);

  /** What a verified pack version asks for, in the pack's order. */
  List<EvidenceDefinition> evidenceDefinitions(UUID packVersionId);

  /** True when the active tenant is entitled to the pack. */
  boolean entitled(String packId);

  /**
   * A kind of component as the pack declares it.
   *
   * @param decision the only scope decision it goes with, {@code in} or {@code out}
   * @param exact whether the pack says so itself; false for a component that needs investigation
   * @param byDefault whether a proposal of the AI with this decision gets it
   */
  record ScopeCategory(
      String categoryId, String label, String decision, boolean exact, boolean byDefault) {}

  /** The kinds of components of a verified pack version, in the pack's order; often none. */
  List<ScopeCategory> scopeCategories(UUID packVersionId);

  /**
   * Their labels by id, for display. Empty when the version fails verification, so that an
   * assessment pinned to it can still be read (ADR-0033 amendment 3).
   */
  Map<String, String> scopeCategoryLabels(UUID packVersionId);

  /** The single published version of a pack, if any. */
  Optional<PackVersion> published(String packId);

  /** The published version, saying whether it fails its integrity check instead of refusing. */
  Optional<Pinned> publishedOrBroken(String packId);

  Optional<PackVersion> version(UUID versionId);

  /**
   * A pinned version's identity for display, with whether it failed verification. Never its
   * content: anything that uses the content calls {@link #version(UUID)}, which refuses a version
   * that fails (ADR-0033 amendments 2 and 3).
   */
  record Pinned(PackVersion version, boolean integrityFailed) {}

  Optional<Pinned> pinned(UUID versionId);

  Optional<PackVersion> version(String packId, String packVersion);

  /** Rules of a pack version that cover {@code requirementId} and have {@code ruleType}. */
  List<Rule> rules(UUID packVersionId, String requirementId, String ruleType);

  /** Every rule of a pack version that covers {@code requirementId}, in rule id order. */
  List<Rule> rules(UUID packVersionId, String requirementId);

  /** Every requirement of a verified pack version, headings too, in the order of the catalogue. */
  List<Requirement> requirements(UUID packVersionId);

  /** A requirement of a verified pack version, if it is in the catalogue. */
  Optional<Requirement> requirement(UUID packVersionId, String requirementId);

  /**
   * The short titles of a version's requirements by id, for display. Empty when the version fails
   * verification, so that an assessment pinned to it can still be read (ADR-0033 amendment 3).
   */
  Map<String, String> titles(UUID packVersionId);

  /** A requirement's normative text, only where the pack's licence permits showing it. */
  Optional<String> permittedText(UUID packVersionId, String requirementId);

  /** True when the requirement is in the pack version's catalogue (citation check, G6). */
  boolean requirementExists(UUID packVersionId, String requirementId);

  /**
   * The highest registered rules-runtime version that satisfies the pack version's range, which an
   * assessment pins exactly (ADR-0025 §6).
   */
  Optional<String> runtimeFor(PackVersion version);
}
