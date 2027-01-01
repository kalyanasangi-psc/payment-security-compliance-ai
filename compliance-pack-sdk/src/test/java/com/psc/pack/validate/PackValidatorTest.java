package com.psc.pack.validate;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.pack.TestPacks;
import com.psc.pack.model.Issue;
import com.psc.pack.schema.PackSchemas;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * psc-pack validate: schemas plus cross-file checks (FR-PACK-01, -04, -07, -09; FR-RULE-03, -04).
 */
class PackValidatorTest {

  private static PackValidator validator;
  private static PackContent sds1;

  @BeforeAll
  static void load() throws Exception {
    validator = new PackValidator(new PackSchemas());
    sds1 = TestPacks.load("sds-1");
  }

  private static List<String> codes(PackContent pack) throws Exception {
    return validator.validate(pack, TestPacks.register()).stream().map(Issue::code).toList();
  }

  @Test
  void bothSyntheticPacksAreValid() throws Exception {
    assertThat(validator.validate(sds1, TestPacks.register())).isEmpty();
    assertThat(validator.validate(TestPacks.load("sds-2"), TestPacks.register())).isEmpty();
  }

  @Test
  void schemaErrorsAreFieldLevel() throws Exception {
    var issues =
        validator.validate(
            TestPacks.edit(sds1, "rules/scope-core.json", r -> r.without("failureRationale")),
            TestPacks.register());
    assertThat(issues)
        .anySatisfy(i -> {
          assertThat(i.code()).isEqualTo("SCHEMA");
          assertThat(i.file()).isEqualTo("rules/scope-core.json");
        });
  }

  @Test
  void anEvidenceDefinitionIsDefinedOnce() throws Exception {
    PackContent twice =
        TestPacks.edit(
            sds1,
            "evidence-definitions.json",
            r -> {
              ((tools.jackson.databind.node.ObjectNode) r.path("definitions").get(1))
                  .put("definitionId", "SDS-EV-ENC");
              return r;
            });
    assertThat(validator.validate(twice, TestPacks.register()))
        .anySatisfy(i -> assertThat(i.message()).contains("duplicate evidence definition"));
  }

  @Test
  void evidenceThatOnlyAHeadingNeedsIsAnError() throws Exception {
    PackContent heading =
        TestPacks.edit(
            sds1,
            "evidence-definitions.json",
            r -> {
              ObjectNode first = (ObjectNode) r.path("definitions").get(0);
              first.putArray("requirementIds").add("HEADING");
              first.putArray("testingProcedureIds");
              return r;
            });
    heading =
        TestPacks.edit(
            heading,
            "catalogue.json",
            r -> {
              ((tools.jackson.databind.node.ArrayNode) r.path("requirements"))
                  .add(
                      ((ObjectNode) r.path("requirements").get(0).deepCopy())
                          .put("requirementId", "HEADING")
                          .put("assessable", false));
              return r;
            });
    assertThat(validator.validate(heading, TestPacks.register()))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("EVIDENCE_WITHOUT_USE"));
  }

  private static final String GUIDE = "knowledge/encryption-guide.json";

  private static List<Issue> withGuide(java.util.function.Consumer<ObjectNode> change)
      throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            GUIDE,
            r -> {
              change.accept(r);
              return r;
            }),
        TestPacks.register());
  }

  /** Without the right to the full text no guidance is published either (B-01). */
  @Test
  void knowledgeDocumentsNeedALicenceForTheFullText() throws Exception {
    PackContent restricted =
        TestPacks.edit(
            sds1,
            "manifest.json",
            r -> {
              ((ObjectNode) r.path("licensing")).put("fullTextPermitted", false);
              return r;
            });
    assertThat(validator.validate(restricted, TestPacks.register()))
        .anySatisfy(i -> {
          assertThat(i.code()).isEqualTo("LICENSING");
          assertThat(i.file()).isEqualTo(GUIDE);
        });
  }

  @Test
  void aKnowledgeSectionExplainsRequirementsOfThisPackAndIsUnique() throws Exception {
    assertThat(
            withGuide(r ->
                ((ObjectNode) r.path("sections").get(0)).putArray("requirementIds").add("SDS-9.9")))
        .anySatisfy(i -> {
          assertThat(i.code()).isEqualTo("UNKNOWN_REQUIREMENT");
          assertThat(i.file()).isEqualTo(GUIDE);
        });
    assertThat(
            withGuide(r ->
                ((ObjectNode) r.path("sections").get(1))
                    .put("sectionId", r.path("sections").get(0).path("sectionId").asString())))
        .anySatisfy(i -> assertThat(i.message()).contains("duplicate section"));
    assertThat(withGuide(r -> r.put("documentId", "SDS-GUIDE-KEY")))
        .anySatisfy(i -> assertThat(i.message()).contains("duplicate knowledge document"));
    assertThat(withGuide(r -> r.put("packVersion", "0.0.1")))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("PACK_MISMATCH"));
  }

  /** Changes the first definition, which asks {@code evidence.encryption_config.encrypted}. */
  private static List<Issue> withQuestions(java.util.function.Consumer<ObjectNode> change)
      throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            "evidence-definitions.json",
            r -> {
              change.accept((ObjectNode) r.path("definitions").get(0));
              return r;
            }),
        TestPacks.register());
  }

  @Test
  void aQuestionIsUsedByASufficiencyRuleAndAskedOnce() throws Exception {
    ObjectNode question = tools.jackson.databind.json.JsonMapper.shared().createObjectNode();
    question.put("fact", "encrypted").put("type", "boolean").put("text", "Is it encrypted?");
    assertThat(withQuestions(d -> d.withArray("questions").add(question.deepCopy())))
        .anySatisfy(i -> assertThat(i.message()).contains("duplicate question"));
    assertThat(
            withQuestions(
                d -> d.withArray("questions").add(question.deepCopy().put("fact", "other"))))
        .anySatisfy(i -> assertThat(i.message()).contains("no evidence_sufficiency rule uses"));
    assertThat(withQuestions(d -> d.remove("factKey")))
        .anySatisfy(i -> assertThat(i.message()).contains("need a factKey"));
    assertThat(
            withQuestions(
                d -> d.withArray("questions").add(question.deepCopy().put("type", "text"))))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SCHEMA"));
    // Packs without questions stay valid.
    assertThat(withQuestions(d -> d.remove("questions"))).isEmpty();
  }

  /** Changes the definition whose question GitHub or Jenkins can answer. */
  private static List<Issue> withMapping(java.util.function.Consumer<ObjectNode> change)
      throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            "evidence-definitions.json",
            r -> {
              for (var d : r.path("definitions")) {
                if (d.path("definitionId").asString().equals("SDS-EV-BUILD")) {
                  change.accept((ObjectNode) d);
                }
              }
              return r;
            }),
        TestPacks.register());
  }

  @Test
  void aCollectedValueAnswersAQuestionFromASourceThePackAccepts() throws Exception {
    assertThat(withMapping(d -> d.putArray("acceptableSources").add("jenkins")))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SOURCE_NOT_ACCEPTED"));
    assertThat(
            withMapping(d ->
                ((ObjectNode) d.path("collectorMappings").get(0).path("answers").get(0))
                    .put("fact", "other")))
        .anySatisfy(i -> assertThat(i.message()).contains("does not ask other"));
    assertThat(withMapping(d -> ((ObjectNode) d.path("questions").get(0)).put("type", "integer")))
        .anySatisfy(i -> assertThat(i.message()).contains("no yes/no question"));
    assertThat(
            withMapping(d -> {
              var answers = d.path("collectorMappings").get(0).withArray("answers");
              answers.add(answers.get(0).deepCopy());
            }))
        .anySatisfy(i -> assertThat(i.message()).contains("two answers"));
    assertThat(
            withMapping(d ->
                ((ObjectNode) d.path("collectorMappings").get(0).path("answers").get(0))
                    .put("field", "allSucceeded")))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SCHEMA"));
    // Mappings without answers stay valid, whatever they are called.
    assertThat(
            withMapping(
                d -> d.path("collectorMappings").forEach(m -> ((ObjectNode) m).remove("answers"))))
        .isEmpty();
  }

  private static List<Issue> withDiscovery(java.util.function.Consumer<ObjectNode> change)
      throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            "discovery.json",
            r -> {
              change.accept(r);
              return r;
            }),
        TestPacks.register());
  }

  @Test
  void discoveryAsksExactlyForWhatScopeAndApplicabilityRulesUse() throws Exception {
    assertThat(withDiscovery(d -> d.withArray("questions").remove(0)))
        .anySatisfy(i -> {
          assertThat(i.code()).isEqualTo("MISSING_QUESTION");
          assertThat(i.message()).contains("environment.stores_demo_data");
        });
    ObjectNode question = tools.jackson.databind.json.JsonMapper.shared().createObjectNode();
    question.put("fact", "environment.manages_keys").put("type", "boolean").put("text", "Again?");
    assertThat(withDiscovery(d -> d.withArray("questions").add(question.deepCopy())))
        .anySatisfy(i -> assertThat(i.message()).contains("duplicate question"));
    assertThat(
            withDiscovery(d ->
                d.withArray("questions")
                    .add(question.deepCopy().put("fact", "environment.colour"))))
        .anySatisfy(i -> assertThat(i.message()).contains("no applicability or scope rule"));
    assertThat(
            withDiscovery(d ->
                d.withArray("questions")
                    .add(question.deepCopy().put("fact", "evidence.encryption_config.encrypted"))))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SCHEMA"));
    assertThat(withDiscovery(d -> d.remove("componentsQuestion")))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SCHEMA"));
    assertThat(withDiscovery(d -> d.put("packVersion", "0.1.0"))).isNotEmpty();
  }

  @Test
  void blockedOrUnknownSourcesAreRejected() throws Exception {
    PackContent pci =
        TestPacks.edit(
            sds1,
            PackContent.MANIFEST,
            m -> {
              ((ObjectNode) m.path("sourceRegister")).put("registerEntryId", "SRC-PCI-DSS");
              return m;
            });
    assertThat(codes(pci)).contains("SOURCE_BLOCKED");
    PackContent unknown =
        TestPacks.edit(
            sds1,
            PackContent.MANIFEST,
            m -> {
              ((ObjectNode) m.path("sourceRegister")).put("registerEntryId", "SRC-NOPE");
              return m;
            });
    assertThat(codes(unknown)).contains("SOURCE_UNKNOWN");
  }

  @Test
  void executableExtensionsAreRejected() throws Exception {
    PackContent pack =
        TestPacks.edit(
            sds1,
            PackContent.MANIFEST,
            m -> {
              m.putArray("executableExtensions").add("plugin.jar");
              return m;
            });
    assertThat(validator.validate(pack, TestPacks.register()))
        .anySatisfy(i -> assertThat(i.message()).contains("extensions disabled"));
  }

  @Test
  void unapprovedOrSingleApproverRulesAreRejected() throws Exception {
    PackContent drafted =
        TestPacks.edit(
            sds1,
            "rules/sufficiency-1.1.json",
            r -> {
              r.put("origin", "ai_drafted");
              r.putObject("approval").put("status", "in_review");
              return r;
            });
    assertThat(codes(drafted)).contains("NOT_APPROVED");
    PackContent oneApprover =
        TestPacks.edit(
            sds1,
            "rules/sufficiency-1.1.json",
            r -> {
              var approvers = r.path("approval").path("approvers");
              ((ObjectNode) approvers.get(1))
                  .put("principalId", approvers.get(0).path("principalId").asString());
              return r;
            });
    assertThat(codes(oneApprover)).contains("APPROVERS");
  }

  /** A heading has no status, so the test would be needed by nothing. */
  @Test
  void aTestForAHeadingIsRefused() throws Exception {
    String heading =
        sds1.files()
            .get("catalogue.json")
            .path("requirements")
            .valueStream()
            .filter(r -> !r.path("assessable").asBoolean(true))
            .findFirst()
            .orElseThrow()
            .path("requirementId")
            .asString();
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "test-definitions.json",
                    d -> {
                      ((ObjectNode) d.path("tests").get(0))
                          .putArray("applicableRequirements")
                          .add(heading);
                      return d;
                    })))
        .contains("NOT_ASSESSABLE");
  }

  @Test
  void crossReferencesAreChecked() throws Exception {
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "rules/scope-core.json",
                    r -> {
                      r.putArray("requirementIds").add("SDS-9.9");
                      return r;
                    })))
        .contains("UNKNOWN_REQUIREMENT");
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "rules/freshness-1.1.json",
                    r -> {
                      r.putArray("requiredEvidence").add("SDS-EV-NONE");
                      return r;
                    })))
        .contains("UNKNOWN_EVIDENCE");
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "rules/freshness-1.1.json",
                    r -> {
                      r.putArray("inputFacts").add("evidence.unknown_key.age_days");
                      return r;
                    })))
        .contains("UNKNOWN_FACT");
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "rules/freshness-1.1.json",
                    r -> {
                      r.putArray("testingProcedureRefs").add("SDS-9.a");
                      return r;
                    })))
        .contains("UNKNOWN_PROCEDURE");
  }

  @Test
  void everyAssessableRequirementNeedsApplicabilityAndSufficiencyRules() throws Exception {
    var files = new HashMap<>(sds1.files());
    files.remove("rules/sufficiency-1.2.json");
    PackContent pack =
        TestPacks.edit(
            new PackContent(files),
            PackContent.MANIFEST,
            m -> {
              var rules = m.path("contents").withArray("rules");
              for (int i = 0; i < rules.size(); i++) {
                if ("rules/sufficiency-1.2.json".equals(rules.get(i).asString())) {
                  rules.remove(i);
                }
              }
              return m;
            });
    assertThat(validator.validate(pack, TestPacks.register()))
        .anySatisfy(i -> {
          assertThat(i.code()).isEqualTo("MISSING_RULE");
          assertThat(i.message()).contains("SDS-1.2");
        });
  }

  @Test
  void criticalRequirementsNeedTrustLevelT3OrHigher() throws Exception {
    PackContent pack =
        TestPacks.edit(
            sds1,
            "rules/sufficiency-1.1.json",
            r -> {
              ((ObjectNode) r.path("sufficiency")).put("minTrustLevel", "T2_manual_upload");
              return r;
            });
    assertThat(codes(pack)).contains("CRITICAL_TRUST");
  }

  @Test
  void licensingModeIsRespected() throws Exception {
    PackContent pack =
        TestPacks.edit(
            sds1,
            PackContent.MANIFEST,
            m -> {
              ((ObjectNode) m.path("licensing")).put("fullTextPermitted", false);
              return m;
            });
    assertThat(codes(pack)).contains("LICENSING");
    PackContent sds2 = TestPacks.load("sds-2");
    PackContent text =
        TestPacks.edit(
            sds2,
            "catalogue.json",
            c -> {
              ((ObjectNode) c.path("requirements").get(1))
                  .put("normativeText", "Copied licensed text");
              return c;
            });
    assertThat(codes(text)).contains("SCHEMA");
  }

  @Test
  void filesMustBeListedAndPathsSafe() throws Exception {
    assertThat(codes(TestPacks.with(sds1, "extra.json", "{}"))).contains("UNREFERENCED_FILE");
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    PackContent.MANIFEST,
                    m -> {
                      m.path("contents").withArray("rules").add("../outside.json");
                      return m;
                    })))
        .contains("INVALID_PATH");
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    PackContent.MANIFEST,
                    m -> {
                      ((ObjectNode) m.path("contents")).put("remediationGuidance", "g.json");
                      return m;
                    })))
        .contains("UNSUPPORTED_CONTENT");
  }

  /** Review 1.3c M5: principals are namespaced, compared in canonical form. */
  @Test
  void principalsAreNamespacedAndComparedCanonically() throws Exception {
    PackContent bare =
        TestPacks.edit(
            sds1,
            "rules/scope-core.json",
            r -> {
              ((ObjectNode) r.path("approval")).put("authoredBy", "synthetic-author");
              return r;
            });
    assertThat(codes(bare)).contains("SCHEMA", "PRINCIPAL_FORMAT");
    PackContent upper =
        TestPacks.edit(
            sds1,
            "rules/scope-core.json",
            r -> {
              ((ObjectNode) r.path("approval").path("approvers").get(0))
                  .put("principalId", "email:Reviewer-A@packs.example.test");
              return r;
            });
    assertThat(codes(upper)).contains("SCHEMA");
    PackContent subject =
        TestPacks.edit(
            sds1,
            "rules/scope-core.json",
            r -> {
              ((ObjectNode) r.path("approval").path("approvers").get(0))
                  .put("principalId", "workforce:auth0|reviewer-1");
              return r;
            });
    assertThat(codes(subject)).doesNotContain("SCHEMA", "PRINCIPAL_FORMAT", "APPROVERS");
    assertThat(PackValidator.canonicalPrincipal("EMAIL:A@B.test")).isEqualTo("email:a@b.test");
    assertThat(PackValidator.canonicalPrincipal("workforce:AbC")).isEqualTo("workforce:AbC");
    assertThat(PackValidator.canonicalPrincipal("a.smith")).isNull();
    // No case folding of non-ASCII (KELVIN SIGN would fold to "k").
    assertThat(PackValidator.canonicalPrincipal("email:\u212Aate@corp.test")).isNull();
    assertThat(PackValidator.canonicalPrincipal(" email:a@b.test")).isNull();
  }

  /** Review 1.4 M5: the author is named and may not approve. */
  @Test
  void authorsCannotApproveTheirOwnWork() throws Exception {
    PackContent self =
        TestPacks.edit(
            sds1,
            "rules/scope-core.json",
            r -> {
              ((ObjectNode) r.path("approval"))
                  .put("authoredBy", "email:reviewer-a@packs.example.test");
              return r;
            });
    assertThat(codes(self)).contains("APPROVERS");
    PackContent anonymous =
        TestPacks.edit(
            sds1,
            "rules/scope-core.json",
            r -> {
              ((ObjectNode) r.path("approval")).remove("authoredBy");
              return r;
            });
    assertThat(codes(anonymous)).contains("SCHEMA");
  }

  @Test
  void namespaceOnlyInputFactsAreRejected() throws Exception {
    assertThat(
            codes(
                TestPacks.edit(
                    sds1,
                    "rules/scope-core.json",
                    r -> {
                      r.putArray("inputFacts").add("environment");
                      return r;
                    })))
        .contains("UNKNOWN_FACT");
  }

  /** Review 1.4 L8: duplicate keys, symlinks and invalid UTF-8 are refused when loading. */
  @Test
  void loaderRefusesDuplicateKeysSymlinksAndInvalidUtf8(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    java.nio.file.Files.writeString(dir.resolve("manifest.json"), "{\"a\":1,\"a\":2}");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> PackContent.fromDirectory(dir))
        .isInstanceOf(RuntimeException.class);
    java.nio.file.Files.writeString(dir.resolve("manifest.json"), "{}");
    java.nio.file.Path outside = java.nio.file.Files.createTempFile("outside", ".json");
    java.nio.file.Files.createSymbolicLink(dir.resolve("linked.json"), outside);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> PackContent.fromDirectory(dir))
        .hasMessageContaining("symbolic links");
    java.nio.file.Files.delete(dir.resolve("linked.json"));
    java.nio.file.Files.write(dir.resolve("bad.json"), new byte[] {'"', (byte) 0xC3, '"'});
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> PackContent.fromDirectory(dir))
        .hasMessageContaining("UTF-8");
  }

  private static List<Issue> withCategories(java.util.function.Consumer<ArrayNode> change)
      throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            "manifest.json",
            m -> {
              change.accept((ArrayNode) m.path("contents").path("scopeCategories"));
              return m;
            }),
        TestPacks.register());
  }

  private static ObjectNode category(ArrayNode all, int i) {
    return (ObjectNode) all.get(i);
  }

  @Test
  void aRefusedCategoryIsNamedByItsPlaceAndNotByItsValue() throws Exception {
    String card = "41111111" + "11111111";
    assertThat(
            withCategories(all -> {
              category(all, 0).put("categoryId", card).put("defaultFor", card);
              category(all, 1).put("categoryId", card);
            }))
        .filteredOn(i -> i.code().equals("SCOPE_CATEGORY"))
        .isNotEmpty()
        .noneSatisfy(i -> assertThat(i.message()).contains(card))
        .anySatisfy(i -> assertThat(i.message()).contains("no. 2"));
  }

  @Test
  void aDefaultNeedsTheInterfaceThatKnowsIt() throws Exception {
    for (String range :
        List.of(
            ">=1.0.0 <2.0.0",
            ">=1.0.1 <2.0.0",
            ">1.0.5",
            "1.0.0",
            "<2.0.0",
            "any",
            "^1.1.0",
            ">=1.1.0 || 1.0.0")) {
      assertThat(withPlatform(range, false))
          .as(range)
          .anySatisfy(i -> assertThat(i.message()).contains("start at 1.1.0"));
    }
    for (String range : List.of(">=1.1.0 <2.0.0", "1.1.0", "=1.2.3", ">=2.0.0")) {
      assertThat(withPlatform(range, false)).as(range).isEmpty();
    }
    assertThat(withPlatform(">=1.0.0 <2.0.0", true)).isEmpty();
  }

  private static List<Issue> withPlatform(String range, boolean withoutDefaults) throws Exception {
    return validator.validate(
        TestPacks.edit(
            sds1,
            "manifest.json",
            m -> {
              ((ObjectNode) m.path("compatibility")).put("platformApi", range);
              if (withoutDefaults) {
                m.path("contents")
                    .path("scopeCategories")
                    .forEach(c -> ((ObjectNode) c).remove("defaultFor"));
              }
              return m;
            }),
        TestPacks.register());
  }

  @Test
  void aScopeCategoryIsListedOnceAndHasOneFittingDefault() throws Exception {
    assertThat(withCategories(all -> all.add(category(all, 0).deepCopy().without("defaultFor"))))
        .singleElement()
        .satisfies(i -> {
          assertThat(i.code()).isEqualTo("SCOPE_CATEGORY");
          assertThat(i.message()).contains("listed twice");
        });
    assertThat(withCategories(all -> category(all, 1).putObject("label").put("en", "CORE system")))
        .singleElement()
        .satisfies(i -> assertThat(i.message()).contains("name of another one"));
    for (String odd :
        List.of(
            "  ",
            "Core  system",
            "Core system ",
            "Co\u200bre system",
            "Core system\ufe0f",
            "C\u043ere system",
            "Core\u00a0system",
            "Core\nsystem")) {
      assertThat(withCategories(all -> category(all, 1).putObject("label").put("en", odd)))
          .as(odd)
          .singleElement()
          .satisfies(i -> assertThat(i.message()).contains("plain characters"));
    }
    assertThat(withCategories(all -> category(all, 1).put("defaultFor", "in")))
        .singleElement()
        .satisfies(i -> assertThat(i.message()).contains("second default for its decision"));
    assertThat(withCategories(all -> category(all, 0).put("defaultFor", "neither")))
        .anySatisfy(i -> assertThat(i.code()).isEqualTo("SCHEMA"));
    // What still needs investigation, and what the pack leaves open, never stands for "out".
    for (String undecided : new String[] {"investigate", "yes", ""}) {
      assertThat(
              withCategories(all -> {
                category(all, 2).remove("defaultFor");
                ObjectNode c = category(all, 1);
                c.put("defaultFor", "out");
                if (undecided.isEmpty()) {
                  c.remove("inScope");
                } else {
                  c.put("inScope", undecided);
                }
              }))
          .as(undecided)
          .singleElement()
          .satisfies(
              i -> assertThat(i.message()).contains("cannot be the default for that decision"));
    }
  }

  @Test
  void packsWithoutDefaultsOrWithoutCategoriesStayValid() throws Exception {
    assertThat(
            withCategories(all -> {
              all.remove(2);
              category(all, 0).remove("defaultFor");
            }))
        .isEmpty();
    assertThat(
            validator.validate(
                TestPacks.edit(
                    sds1,
                    "manifest.json",
                    m -> {
                      ((ObjectNode) m.path("contents")).remove("scopeCategories");
                      return m;
                    }),
                TestPacks.register()))
        .isEmpty();
  }
}
