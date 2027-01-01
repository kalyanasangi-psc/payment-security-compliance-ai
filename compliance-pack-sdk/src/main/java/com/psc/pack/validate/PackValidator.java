package com.psc.pack.validate;

import com.psc.pack.model.Issue;
import com.psc.pack.schema.PackSchemas;
import com.psc.pack.source.SourceRegister;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * {@code psc-pack validate}: JSON Schema for every file plus the cross-file checks of
 * COMPLIANCE_PACK_SDK §4, the source register (FR-PACK-09), the licensing mode, approvals
 * (FR-RULE-04) and the executable-extension ban (FR-PACK-07). Pure: no I/O.
 */
public final class PackValidator {

  /** Fact namespaces available to rules (ADR-0007 amendment 1). */
  public static final Set<String> FACT_NAMESPACES =
      Set.of("environment", "component", "flow", "evidence", "assessment");

  /** Rules whose facts are asked for in discovery, and the namespaces a person can answer. */
  private static final Set<String> ASKING_RULES = Set.of("applicability", "scope");

  private static final Set<String> ASKED_NAMESPACES = Set.of("environment", "component");

  private static final List<String> TRUST_ORDER =
      List.of(
          "T0_ai_generated_draft",
          "T1_customer_declaration",
          "T2_manual_upload",
          "T3_automated_scanner",
          "T4_direct_system_api",
          "T5_signed_report",
          "T6_assessor_observation",
          "T7_laboratory_report");

  private final PackSchemas schemas;

  public PackValidator(PackSchemas schemas) {
    this.schemas = schemas;
  }

  public List<Issue> validate(PackContent pack, SourceRegister register) {
    List<Issue> issues = new ArrayList<>();
    JsonNode manifest = pack.files().get(PackContent.MANIFEST);
    if (manifest == null) {
      issues.add(Issue.of("MISSING_MANIFEST", PackContent.MANIFEST, "manifest.json is required"));
      return issues;
    }
    if (manifest.path("executableExtensions").size() > 0) {
      issues.add(
          Issue.of(
              "EXTENSIONS_DISABLED",
              PackContent.MANIFEST,
              "extensions disabled: executable extensions are not allowed (FR-PACK-07)"));
    }
    issues.addAll(schemas.validate("pack-manifest", PackContent.MANIFEST, manifest));
    Map<String, String> kinds = contentKinds(manifest, issues);
    for (String path : pack.files().keySet()) {
      if (!path.equals(PackContent.MANIFEST) && !kinds.containsKey(path)) {
        issues.add(Issue.of("UNREFERENCED_FILE", path, "file is not listed in the manifest"));
      }
    }
    for (Map.Entry<String, String> e : kinds.entrySet()) {
      JsonNode doc = pack.files().get(e.getKey());
      if (doc == null) {
        issues.add(Issue.of("MISSING_FILE", e.getKey(), "file listed in the manifest is missing"));
      } else {
        issues.addAll(schemas.validate(e.getValue(), e.getKey(), doc));
      }
    }
    checkSource(manifest, register, issues);
    checkApproval(PackContent.MANIFEST, "pack", manifest.path("approval"), issues);
    checkScopeCategories(manifest, issues);
    crossReferences(pack, manifest, kinds, issues);
    return issues;
  }

  /** A range whose lower bound is written out; bounded numbers, so parsing cannot fail. */
  private static final Pattern RANGE_PART =
      Pattern.compile("(>=|<=|>|<|=)?(\\d{1,4})\\.(\\d{1,4})\\.\\d{1,4}");

  /**
   * One id and one name, one default per decision, and a default only for the decision its category
   * allows. The messages give positions, never values of the pack: an operator's refusal is audited
   * with them, and nobody has checked those values for prohibited data yet.
   */
  private static void checkScopeCategories(JsonNode manifest, List<Issue> issues) {
    Set<String> ids = new HashSet<>();
    Set<String> names = new HashSet<>();
    Set<String> defaults = new HashSet<>();
    int position = 0;
    for (JsonNode c : manifest.path("contents").path("scopeCategories")) {
      position++;
      if (!ids.add(c.path("categoryId").asString(""))) {
        issues.add(scopeCategory(position, "is listed twice"));
      } else {
        String label = c.path("label").path("en").asString("");
        if (!ScopeCategories.plain(label)) {
          issues.add(scopeCategory(position, "needs a name of plain characters and single spaces"));
        } else if (!names.add(ScopeCategories.name(label))) {
          issues.add(scopeCategory(position, "has the name of another one"));
        }
      }
      String decision = c.path("defaultFor").asString("");
      if (decision.isEmpty()) {
        continue;
      }
      if (!defaults.add(decision)) {
        issues.add(scopeCategory(position, "is a second default for its decision"));
      }
      if (!decision.equals(ScopeCategories.decision(c.path("inScope").asString("")))) {
        issues.add(scopeCategory(position, "cannot be the default for that decision"));
      }
    }
    if (!defaults.isEmpty()
        && !startsAt11(manifest.path("compatibility").path("platformApi").asString(""))) {
      issues.add(
          Issue.of(
              "SCOPE_CATEGORY",
              PackContent.MANIFEST,
              "defaultFor needs compatibility.platformApi to start at 1.1.0 or later"));
    }
  }

  /** Interface 1.0 does not know {@code defaultFor}, so no 1.0 release may be claimed. */
  private static boolean startsAt11(String range) {
    boolean bounded = false;
    for (String part : range.strip().split("\\s+")) {
      Matcher m = RANGE_PART.matcher(part);
      if (!m.matches()) {
        return false;
      }
      int major = Integer.parseInt(m.group(2));
      boolean late = major > 1 || (major == 1 && Integer.parseInt(m.group(3)) >= 1);
      bounded |= late && !(m.group(1) != null && m.group(1).startsWith("<"));
    }
    return bounded;
  }

  private static Issue scopeCategory(int position, String problem) {
    return Issue.of(
        "SCOPE_CATEGORY", PackContent.MANIFEST, "scope category no. " + position + " " + problem);
  }

  /** Pack-relative path → schema name for every file listed in the manifest. */
  public static Map<String, String> kindsOf(JsonNode manifest) {
    return contentKinds(manifest, new ArrayList<>());
  }

  private static Map<String, String> contentKinds(JsonNode manifest, List<Issue> issues) {
    JsonNode c = manifest.path("contents");
    Map<String, String> kinds = new LinkedHashMap<>();
    single(c, "requirementCatalogue", "requirement-catalogue", kinds, issues);
    many(c, "rules", "rule", kinds, issues);
    single(c, "evidenceDefinitions", "evidence-definition", kinds, issues);
    single(c, "discovery", "discovery", kinds, issues);
    many(c, "knowledgeDocuments", "knowledge-document", kinds, issues);
    single(c, "testDefinitions", "security-test-definition", kinds, issues);
    single(c, "statusMapping", "status-mapping", kinds, issues);
    many(c, "workflowExtensions", "workflow-extension", kinds, issues);
    single(c, "uiConfiguration", "ui-configuration", kinds, issues);
    many(c, "reportTemplates", "report-template", kinds, issues);
    for (String unsupported :
        List.of(
            "crossStandardMappings",
            "remediationGuidance",
            "assessorApprovalRequirements",
            "laboratoryRequirements",
            "regressionDataset",
            "aiEvaluationDataset")) {
      if (c.has(unsupported)) {
        issues.add(
            Issue.of(
                "UNSUPPORTED_CONTENT",
                PackContent.MANIFEST,
                "contents." + unsupported + " has no schema yet and is not accepted"));
      }
    }
    return kinds;
  }

  private static void single(
      JsonNode c, String key, String schema, Map<String, String> kinds, List<Issue> issues) {
    if (c.has(key)) {
      addPath(c.path(key).asString(""), schema, kinds, issues);
    }
  }

  private static void many(
      JsonNode c, String key, String schema, Map<String, String> kinds, List<Issue> issues) {
    for (JsonNode p : c.path(key)) {
      addPath(p.asString(""), schema, kinds, issues);
    }
  }

  private static void addPath(
      String path, String schema, Map<String, String> kinds, List<Issue> issues) {
    if (path.isEmpty()
        || path.startsWith("/")
        || path.contains("\\")
        || path.contains("..")
        || !path.endsWith(".json")
        || path.equals(PackContent.MANIFEST)) {
      issues.add(Issue.of("INVALID_PATH", PackContent.MANIFEST, "invalid content path: " + path));
      return;
    }
    if (kinds.put(path, schema) != null) {
      issues.add(Issue.of("DUPLICATE_PATH", PackContent.MANIFEST, "path listed twice: " + path));
    }
  }

  private static void checkSource(JsonNode manifest, SourceRegister register, List<Issue> issues) {
    String id = manifest.path("sourceRegister").path("registerEntryId").asString("");
    var entry = register.entry(id);
    if (entry.isEmpty()) {
      issues.add(
          Issue.of("SOURCE_UNKNOWN", PackContent.MANIFEST, "register entry not found: " + id));
    } else if (!"available".equals(entry.get().status())) {
      issues.add(
          Issue.of(
              "SOURCE_BLOCKED",
              PackContent.MANIFEST,
              "register entry " + id + " is " + entry.get().status() + " (FR-PACK-09)"));
    } else if (!entry
        .get()
        .standardId()
        .equals(manifest.path("standard").path("standardId").asString(""))) {
      issues.add(
          Issue.of(
              "SOURCE_MISMATCH", PackContent.MANIFEST, "register entry is for another standard"));
    }
  }

  /**
   * Approval principals: {@code email:<lower-case address>} or {@code workforce:<IdP subject>}
   * (ADR-0033 amendment 1, review 1.3c M5). The same expression as the schema's {@code principal}.
   */
  public static final java.util.regex.Pattern PRINCIPAL =
      java.util.regex.Pattern.compile(
          "^(email:[a-z0-9._%+-]{1,64}@([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}"
              + "|workforce:[A-Za-z0-9._:|+@-]{1,255})$");

  /**
   * The canonical form of a principal for comparison: e-mail principals in lower case, workforce
   * subjects exact; null when the value is not a valid principal.
   */
  public static String canonicalPrincipal(String value) {
    // ASCII only, before any case folding: e.g. KELVIN SIGN would fold to "k" (review M5 L-1).
    if (value == null || !value.chars().allMatch(c -> c >= 0x21 && c < 0x7f)) {
      return null;
    }
    String v =
        value.regionMatches(true, 0, "email:", 0, 6)
            ? "email:" + value.substring(6).toLowerCase(java.util.Locale.ROOT)
            : value;
    return PRINCIPAL.matcher(v).matches() ? v : null;
  }

  /** Approved, with at least two distinct approvers (FR-PACK-04, FR-RULE-04). */
  static void checkApproval(String file, String what, JsonNode approval, List<Issue> issues) {
    if (!"approved".equals(approval.path("status").asString(""))) {
      issues.add(Issue.of("NOT_APPROVED", file, what + " is not approved"));
      return;
    }
    Set<String> approvers = new HashSet<>();
    int listed = 0;
    for (JsonNode a : approval.path("approvers")) {
      listed++;
      String p = canonicalPrincipal(a.path("principalId").asString(""));
      if (p == null) {
        issues.add(
            Issue.of(
                "PRINCIPAL_FORMAT",
                file,
                what + ": approvers must be 'email:<address>' or 'workforce:<subject>'"));
      } else {
        approvers.add(p);
      }
    }
    if (approvers.size() < 2 || approvers.size() < listed) {
      issues.add(Issue.of("APPROVERS", file, what + " needs two distinct approvers"));
    }
    String author = canonicalPrincipal(approval.path("authoredBy").asString(""));
    if (author == null && !approval.path("authoredBy").asString("").isEmpty()) {
      issues.add(
          Issue.of(
              "PRINCIPAL_FORMAT",
              file,
              what + ": the author must be 'email:<address>' or 'workforce:<subject>'"));
    }
    if (author == null || approvers.contains(author)) {
      issues.add(
          Issue.of("APPROVERS", file, what + ": the author must be named and must not approve"));
    }
  }

  private void crossReferences(
      PackContent pack, JsonNode manifest, Map<String, String> kinds, List<Issue> issues) {
    String packId = manifest.path("packId").asString("");
    String packVersion = manifest.path("packVersion").asString("");
    String standardId = manifest.path("standard").path("standardId").asString("");
    String standardVersion = manifest.path("standard").path("version").asString("");
    boolean fullText = manifest.path("licensing").path("fullTextPermitted").asBoolean(false);

    Map<String, JsonNode> requirements = new LinkedHashMap<>();
    Set<String> procedures = new HashSet<>();
    Set<String> evidenceIds = new HashSet<>();
    Set<String> factKeys = new HashSet<>();
    Map<String, String> questions = new LinkedHashMap<>();
    Map<String, String> asked = new LinkedHashMap<>();
    Set<String> documents = new HashSet<>();
    Map<String, String> explained = new LinkedHashMap<>();
    List<String> rulePaths = new ArrayList<>();
    for (Map.Entry<String, String> e : kinds.entrySet()) {
      JsonNode doc = pack.files().get(e.getKey());
      if (doc == null) {
        continue;
      }
      switch (e.getValue()) {
        case "requirement-catalogue" -> {
          samePack(e.getKey(), doc, packId, packVersion, issues);
          if (doc.path("fullTextPermitted").asBoolean(false) && !fullText) {
            issues.add(
                Issue.of(
                    "LICENSING",
                    e.getKey(),
                    "catalogue claims full text but the manifest licence does not permit it"));
          }
          for (JsonNode r : doc.path("requirements")) {
            String id = r.path("requirementId").asString("");
            if (requirements.put(id, r) != null) {
              issues.add(Issue.of("DUPLICATE_ID", e.getKey(), "duplicate requirement " + id));
            }
            for (JsonNode p : r.path("testingProcedures")) {
              procedures.add(p.path("procedureId").asString(""));
            }
            if (r.has("paraphrase")) {
              checkApproval(
                  e.getKey(), "paraphrase of " + id, r.path("paraphrase").path("approval"), issues);
            }
          }
        }
        case "evidence-definition" -> {
          samePack(e.getKey(), doc, packId, packVersion, issues);
          for (JsonNode d : doc.path("definitions")) {
            String definitionId = d.path("definitionId").asString("");
            if (!evidenceIds.add(definitionId)) {
              issues.add(
                  Issue.of(
                      "DUPLICATE_ID", e.getKey(), "duplicate evidence definition " + definitionId));
            }
            if (d.has("factKey") && !factKeys.add(d.path("factKey").asString(""))) {
              issues.add(
                  Issue.of(
                      "DUPLICATE_ID",
                      e.getKey(),
                      "duplicate factKey " + d.path("factKey").asString("")));
            }
            for (JsonNode q : d.path("questions")) {
              String fact =
                  "evidence." + d.path("factKey").asString("") + "." + q.path("fact").asString("");
              if (!d.has("factKey")) {
                issues.add(
                    Issue.of(
                        "UNKNOWN_FACT",
                        e.getKey(),
                        "questions of " + definitionId + " need a factKey"));
              } else if (questions.put(fact, e.getKey()) != null) {
                issues.add(Issue.of("DUPLICATE_ID", e.getKey(), "duplicate question " + fact));
              }
            }
          }
        }
        case "discovery" -> {
          samePack(e.getKey(), doc, packId, packVersion, issues);
          for (JsonNode q : doc.path("questions")) {
            String fact = q.path("fact").asString("");
            if (asked.put(fact, e.getKey()) != null) {
              issues.add(Issue.of("DUPLICATE_ID", e.getKey(), "duplicate question " + fact));
            }
          }
        }
        case "knowledge-document" -> {
          samePack(e.getKey(), doc, packId, packVersion, issues);
          if (!fullText) {
            issues.add(
                Issue.of(
                    "LICENSING",
                    e.getKey(),
                    "knowledge documents need a manifest licence that permits the full text"));
          }
          if (!documents.add(doc.path("documentId").asString(""))) {
            issues.add(Issue.of("DUPLICATE_ID", e.getKey(), "duplicate knowledge document"));
          }
          Set<String> sections = new HashSet<>();
          for (JsonNode s : doc.path("sections")) {
            String id = s.path("sectionId").asString("");
            if (!sections.add(id)) {
              issues.add(Issue.of("DUPLICATE_ID", e.getKey(), "duplicate section " + id));
            }
            for (JsonNode r : s.path("requirementIds")) {
              explained.put(r.asString(""), e.getKey());
            }
          }
        }
        case "status-mapping" -> {
          if (!packId.equals(doc.path("packId").asString(""))) {
            issues.add(Issue.of("PACK_MISMATCH", e.getKey(), "packId differs from the manifest"));
          }
        }
        case "rule" -> rulePaths.add(e.getKey());
        default -> {}
      }
    }
    for (JsonNode r : requirements.values()) {
      String parent = r.path("parentId").asString("");
      if (!parent.isEmpty() && !requirements.containsKey(parent)) {
        issues.add(Issue.of("UNKNOWN_REQUIREMENT", "", "parent " + parent + " not in catalogue"));
      }
    }
    explained.forEach((id, path) -> {
      if (!requirements.containsKey(id)) {
        issues.add(
            Issue.of("UNKNOWN_REQUIREMENT", path, "requirement " + id + " not in catalogue"));
      }
    });
    checkEvidenceDefinitions(pack, kinds, requirements, procedures, issues);
    checkTestDefinitions(pack, kinds, requirements, evidenceIds, procedures, issues);

    Map<String, Set<String>> applicability = new HashMap<>();
    Map<String, Set<String>> sufficiency = new HashMap<>();
    Set<String> ruleIds = new HashSet<>();
    Set<String> judged = new HashSet<>();
    Set<String> wanted = new HashSet<>();
    boolean asks = kinds.containsValue("discovery");
    for (String path : rulePaths) {
      JsonNode rule = pack.files().get(path);
      String ruleId = rule.path("ruleId").asString("");
      if (!ruleIds.add(ruleId)) {
        issues.add(Issue.of("DUPLICATE_ID", path, "duplicate rule " + ruleId));
      }
      if (!standardId.equals(rule.path("standardId").asString(""))
          || !standardVersion.equals(rule.path("standardVersion").asString(""))) {
        issues.add(Issue.of("STANDARD_MISMATCH", path, "rule standard differs from the manifest"));
      }
      checkApproval(path, "rule " + ruleId, rule.path("approval"), issues);
      for (JsonNode id : rule.path("requirementIds")) {
        String req = id.asString("");
        if (!requirements.containsKey(req)) {
          issues.add(Issue.of("UNKNOWN_REQUIREMENT", path, "unknown requirement " + req));
        }
        String type = rule.path("ruleType").asString("");
        if ("applicability".equals(type)) {
          applicability.computeIfAbsent(req, k -> new HashSet<>()).add(ruleId);
        } else if ("evidence_sufficiency".equals(type)) {
          sufficiency.computeIfAbsent(req, k -> new HashSet<>()).add(ruleId);
          checkCriticalBar(path, requirements.get(req), rule, issues);
        }
      }
      for (JsonNode p : rule.path("testingProcedureRefs")) {
        if (!procedures.contains(p.asString(""))) {
          issues.add(
              Issue.of("UNKNOWN_PROCEDURE", path, "unknown testing procedure " + p.asString("")));
        }
      }
      for (JsonNode ev : rule.path("requiredEvidence")) {
        if (!evidenceIds.contains(ev.asString(""))) {
          issues.add(
              Issue.of("UNKNOWN_EVIDENCE", path, "unknown evidence definition " + ev.asString("")));
        }
      }
      for (JsonNode f : rule.path("inputFacts")) {
        if ("evidence_sufficiency".equals(rule.path("ruleType").asString(""))) {
          judged.add(f.asString(""));
        }
        String[] parts = f.asString("").split("\\.");
        if (ASKING_RULES.contains(rule.path("ruleType").asString(""))
            && ASKED_NAMESPACES.contains(parts[0])) {
          wanted.add(f.asString(""));
          if (asks && !asked.containsKey(f.asString(""))) {
            issues.add(
                Issue.of(
                    "MISSING_QUESTION", path, "discovery has no question for " + f.asString("")));
          }
        }
        if (!FACT_NAMESPACES.contains(parts[0])) {
          issues.add(Issue.of("UNKNOWN_FACT", path, "unknown fact namespace " + parts[0]));
        } else if (parts.length < 2) {
          issues.add(
              Issue.of(
                  "UNKNOWN_FACT",
                  path,
                  "input facts name a fact, not a whole namespace: " + parts[0]));
        } else if ("evidence".equals(parts[0])
            && (parts.length < 2 || !factKeys.contains(parts[1]))) {
          issues.add(
              Issue.of(
                  "UNKNOWN_FACT",
                  path,
                  "no evidence definition declares factKey for " + f.asString("")));
        }
      }
    }
    asked.forEach((fact, path) -> {
      if (!wanted.contains(fact)) {
        issues.add(
            Issue.of(
                "UNKNOWN_FACT", path, "no applicability or scope rule uses the question " + fact));
      }
    });
    questions.forEach((fact, path) -> {
      if (!judged.contains(fact)) {
        issues.add(
            Issue.of(
                "UNKNOWN_FACT", path, "no evidence_sufficiency rule uses the question " + fact));
      }
    });
    for (Map.Entry<String, JsonNode> e : requirements.entrySet()) {
      if (e.getValue().path("assessable").asBoolean(true)) {
        if (!applicability.containsKey(e.getKey())) {
          issues.add(Issue.of("MISSING_RULE", "", e.getKey() + " has no applicability rule"));
        }
        if (!sufficiency.containsKey(e.getKey())) {
          issues.add(
              Issue.of("MISSING_RULE", "", e.getKey() + " has no evidence_sufficiency rule"));
        }
      }
    }
  }

  private static void checkCriticalBar(
      String path, JsonNode requirement, JsonNode rule, List<Issue> issues) {
    if (requirement == null || !requirement.path("critical").asBoolean(false)) {
      return;
    }
    int level = TRUST_ORDER.indexOf(rule.path("sufficiency").path("minTrustLevel").asString(""));
    if (level < TRUST_ORDER.indexOf("T3_automated_scanner")) {
      issues.add(
          Issue.of(
              "CRITICAL_TRUST",
              path,
              "critical requirement "
                  + requirement.path("requirementId").asString("")
                  + " needs minTrustLevel T3 or higher"));
    }
  }

  private static void checkEvidenceDefinitions(
      PackContent pack,
      Map<String, String> kinds,
      Map<String, JsonNode> requirements,
      Set<String> procedures,
      List<Issue> issues) {
    for (Map.Entry<String, String> e : kinds.entrySet()) {
      if (!"evidence-definition".equals(e.getValue()) || pack.files().get(e.getKey()) == null) {
        continue;
      }
      for (JsonNode d : pack.files().get(e.getKey()).path("definitions")) {
        for (JsonNode r : d.path("requirementIds")) {
          if (!requirements.containsKey(r.asString(""))) {
            issues.add(
                Issue.of(
                    "UNKNOWN_REQUIREMENT", e.getKey(), "unknown requirement " + r.asString("")));
          }
        }
        for (JsonNode p : d.path("testingProcedureIds")) {
          if (!procedures.contains(p.asString(""))) {
            issues.add(
                Issue.of(
                    "UNKNOWN_PROCEDURE",
                    e.getKey(),
                    "unknown testing procedure " + p.asString("")));
          }
        }
        // Else nothing would ever ask for it, and nobody would be told.
        if (!reachesAssessable(d, requirements)) {
          issues.add(
              Issue.of(
                  "EVIDENCE_WITHOUT_USE",
                  e.getKey(),
                  "no assessable requirement needs evidence definition "
                      + d.path("definitionId").asString("")));
        }
        checkCollectedAnswers(e.getKey(), d, issues);
      }
    }
  }

  private static boolean reachesAssessable(
      JsonNode definition, Map<String, JsonNode> requirements) {
    Set<String> named = new HashSet<>();
    definition.path("requirementIds").forEach(r -> named.add(r.asString("")));
    definition.path("testingProcedureIds").forEach(p -> named.add(p.asString("")));
    return requirements.entrySet().stream()
        .filter(r -> r.getValue().path("assessable").asBoolean(true))
        .anyMatch(r ->
            named.contains(r.getKey())
                || r.getValue()
                    .path("testingProcedures")
                    .valueStream()
                    .anyMatch(p -> named.contains(p.path("procedureId").asString(""))));
  }

  /** What a collected value answers: a question of the definition, from a source it accepts. */
  private static void checkCollectedAnswers(String file, JsonNode definition, List<Issue> issues) {
    String id = definition.path("definitionId").asString("");
    Map<String, String> types = new HashMap<>();
    definition
        .path("questions")
        .forEach(q -> types.put(q.path("fact").asString(""), q.path("type").asString("")));
    Set<String> sources = new HashSet<>();
    definition.path("acceptableSources").forEach(s -> sources.add(s.asString("")));
    for (JsonNode m : definition.path("collectorMappings")) {
      if (!m.has("answers")) {
        continue;
      }
      if (!sources.contains(m.path("provider").asString(""))) {
        issues.add(
            Issue.of(
                "SOURCE_NOT_ACCEPTED",
                file,
                id
                    + " does not accept the source "
                    + m.path("provider").asString("")
                    + " that a mapping names"));
      }
      Set<String> answered = new HashSet<>();
      for (JsonNode a : m.path("answers")) {
        String fact = a.path("fact").asString("");
        if (!types.containsKey(fact)) {
          issues.add(Issue.of("UNKNOWN_FACT", file, id + " does not ask " + fact));
        } else if (a.has("every") && !"boolean".equals(types.get(fact))) {
          issues.add(Issue.of("UNKNOWN_FACT", file, id + ": " + fact + " is no yes/no question"));
        }
        if (!answered.add(fact)) {
          issues.add(Issue.of("DUPLICATE_ID", file, id + ": two answers for " + fact));
        }
      }
    }
  }

  private static void checkTestDefinitions(
      PackContent pack,
      Map<String, String> kinds,
      Map<String, JsonNode> requirements,
      Set<String> evidenceIds,
      Set<String> procedures,
      List<Issue> issues) {
    for (Map.Entry<String, String> e : kinds.entrySet()) {
      if (!"security-test-definition".equals(e.getValue())
          || pack.files().get(e.getKey()) == null) {
        continue;
      }
      for (JsonNode t : pack.files().get(e.getKey()).path("tests")) {
        for (JsonNode r : t.path("applicableRequirements")) {
          JsonNode named = requirements.get(r.asString(""));
          if (named != null && !named.path("assessable").asBoolean(true)) {
            issues.add(
                Issue.of(
                    "NOT_ASSESSABLE",
                    e.getKey(),
                    r.asString("") + " is a heading, not a requirement"));
          }
          if (!requirements.containsKey(r.asString(""))) {
            issues.add(
                Issue.of(
                    "UNKNOWN_REQUIREMENT", e.getKey(), "unknown requirement " + r.asString("")));
          }
        }
        for (JsonNode ev : t.path("expectedEvidence")) {
          if (!evidenceIds.contains(ev.asString(""))) {
            issues.add(
                Issue.of(
                    "UNKNOWN_EVIDENCE",
                    e.getKey(),
                    "unknown evidence definition " + ev.asString("")));
          }
        }
        for (JsonNode p : t.path("testingProcedureRefs")) {
          if (!procedures.contains(p.asString(""))) {
            issues.add(
                Issue.of(
                    "UNKNOWN_PROCEDURE",
                    e.getKey(),
                    "unknown testing procedure " + p.asString("")));
          }
        }
      }
    }
  }

  private static void samePack(
      String file, JsonNode doc, String packId, String packVersion, List<Issue> issues) {
    if (!packId.equals(doc.path("packId").asString(""))
        || !packVersion.equals(doc.path("packVersion").asString(""))) {
      issues.add(Issue.of("PACK_MISMATCH", file, "packId/packVersion differ from the manifest"));
    }
  }
}
