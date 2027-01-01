package com.psc.core.packregistry;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * FR-PACK-08: the platform has no standard-specific code. Production sources of Core, the SDK, the
 * portal and the AI service must not name any pack, standard or source-register entry, nor the
 * kinds of components of one standard (FR-SCOPE-04).
 */
class NoPackSpecificCodeTest {

  private static final Pattern SPECIFIC =
      Pattern.compile(
          "(?i)\\bsds-?\\d|\\bsds-large\\b|\\bsdl-|\\bsds2\\b|\\bpci\\b|pci[-_ ]?dss|src-(sds|pci)");

  // The architecture model has a relationship (not a component) of the name security_impacting.
  private static final Pattern KINDS =
      Pattern.compile(
          "(?i)\\bcde\\b|cardholder|\\bconnected_to\\b|security_impacting(?!\" \\| \"hosted_on)|out_of_scope_candidate");

  // Values stored before categories came from the packs, kept so that history stays readable, and
  // the migrations up to the one that marks them.
  private static final Pattern EARLIER =
      Pattern.compile("ScopeCategoryLabels\\.java$|V([1-9]|[1-3]\\d|4[01])__\\w+\\.sql$");

  /** The approved architecture model (ADR-0019) lists that relationship once in each of these. */
  private static final Pattern MODEL =
      Pattern.compile(
          "architecture/(internal/Model\\.java|model\\.ts)$|core/architecture\\.py$|V43__architecture_versions\\.sql$");

  @Test
  void theArchitectureModelNamesOnlyTheRelationship() throws IOException {
    assertThat(
            hits(
                KINDS,
                f -> MODEL.matcher(f.toString()).find(),
                Path.of("src/main"),
                Path.of("../frontend/src"),
                Path.of("../ai-orchestrator/src")))
        .hasSize(4);
    assertThat(
            hits(
                Pattern.compile("['\"]security_impacting['\"]"),
                f -> MODEL.matcher(f.toString()).find(),
                Path.of("src/main")))
        .hasSize(2);
  }

  @Test
  void theArchitectureModelNamesNoOtherKind() throws IOException {
    assertThat(
            hits(
                Pattern.compile(
                    "(?i)\\bcde\\b|cardholder|\\bconnected_to\\b|out_of_scope_candidate"),
                f -> MODEL.matcher(f.toString()).find(),
                Path.of("src/main"),
                Path.of("../frontend/src"),
                Path.of("../ai-orchestrator/src")))
        .isEmpty();
  }

  @Test
  void theCommonPlatformKnowsNoKindOfComponent() throws IOException {
    assertThat(
            hits(
                KINDS,
                f -> !EARLIER.matcher(f.toString()).find() && !MODEL.matcher(f.toString()).find(),
                Path.of("src/main"),
                Path.of("../compliance-pack-sdk/src/main"),
                Path.of("../frontend/src"),
                Path.of("../ai-orchestrator/src")))
        .isEmpty();
  }

  private static final Pattern WRITES_LIFECYCLE_AND_SCOPE =
      Pattern.compile(
          "(?i)insert\\s+into\\s+(psc\\.)?(scope_decision|lifecycle_history)\\b"
              + "|update\\s+(psc\\.)?(scope_decision|lifecycle_history|assessment_version"
              + "|assessment)\\b");

  /** Lifecycle and scope change only in the functions that the transition module calls (V45). */
  @Test
  void onePlaceWritesLifecycleAndScope() throws IOException {
    assertThat(
            hits(
                WRITES_LIFECYCLE_AND_SCOPE,
                f -> f.toString().endsWith(".java"),
                Path.of("src/main")))
        .isEmpty();
    assertThat(
            hits(
                Pattern.compile(
                    "\\b(record_scope_decision|decide_scope_decision|apply_lifecycle_transition"
                        + "|create_next_assessment_version)\\("),
                f -> f.toString().endsWith(".java"),
                Path.of("src/main")))
        .hasSize(4)
        .allMatch(h -> h.contains("transition/internal/persistence/AssessmentStateStore.java"));
    // A migration that writes them has to be looked at and named here.
    assertThat(
            hits(
                WRITES_LIFECYCLE_AND_SCOPE,
                f -> !f.toString().matches(".*/V(5|45|46)__.*"),
                Path.of("src/main/resources/db")))
        .isEmpty();
    // Who completes needs the passkey and has to have seen the results: checked by that caller.
    assertThat(
            hits(
                Pattern.compile("ransitions\\.take\\("),
                f -> f.toString().endsWith(".java"),
                Path.of("src/main")))
        .hasSize(2)
        .allMatch(h -> h.contains("assessment/internal/AssessmentService.java"));
  }

  /** A draft is never evidence (FR-EVP-05): what counts or judges cannot even name its table. */
  @Test
  void onlyTheDraftStoreNamesTheTableOfDrafts() throws IOException {
    assertThat(
            hits(
                Pattern.compile("(?i)draft_document"),
                f -> !f.toString().matches(".*/V48__\\w+\\.sql$"),
                Path.of("src/main")))
        .isNotEmpty()
        .allMatch(h -> h.contains("evidence/internal/persistence/DraftStore.java:"));
    // It is used where drafts are written and read, and where their files are refused.
    assertThat(
            hits(
                Pattern.compile("\\bDraftStore\\b"),
                f -> !f.endsWith("DraftStore.java"),
                Path.of("src/main")))
        .allMatch(h -> h.matches(".*/(DraftService|EvidenceService|IntakeSteps)\\.java:\\d+"));
  }

  @Test
  void productionSourcesNameNoPackOrStandard() throws IOException {
    assertThat(
            hits(
                SPECIFIC,
                f -> true,
                Path.of("src/main"),
                Path.of("../compliance-pack-sdk/src/main")))
        .isEmpty();
  }

  private static List<String> hits(Pattern pattern, Predicate<Path> searched, Path... roots)
      throws IOException {
    List<String> hits = new ArrayList<>();
    for (Path root : roots) {
      try (Stream<Path> files = Files.walk(root)) {
        for (Path file :
            files
                .filter(Files::isRegularFile)
                // OS metadata such as .DS_Store, compiled files and tests are not production
                // source.
                .filter(f -> f.getFileName().toString().matches("[^.].*(?<!\\.pyc)"))
                .filter(f -> !f.getFileName().toString().contains(".test."))
                .filter(searched)
                .toList()) {
          List<String> lines = Files.readAllLines(file);
          for (int i = 0; i < lines.size(); i++) {
            if (pattern.matcher(lines.get(i)).find()) {
              hits.add(file + ":" + (i + 1));
            }
          }
        }
      }
    }
    return hits;
  }
}
