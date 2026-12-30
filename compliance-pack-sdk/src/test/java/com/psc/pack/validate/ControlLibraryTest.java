package com.psc.pack.validate;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.pack.TestPacks;
import com.psc.pack.json.Json;
import com.psc.pack.model.Issue;
import com.psc.pack.schema.PackSchemas;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The common control library: known requirements, two standards, two approvals (FR-MULTI-02). */
class ControlLibraryTest {

  private static final Map<String, Map<String, Set<String>>> PACKS =
      Map.of(
          "sds-1", Map.of("0.7.0", Set.of("SDS-1.2")),
          "sds-2", Map.of("1.0.0", Set.of(), "1.1.0", Set.of("SDS2-LG-1")));

  private static List<String> codes(Consumer<ObjectNode> change) throws IOException {
    ObjectNode library =
        (ObjectNode)
            Json.parse(
                Files.readAllBytes(
                    TestPacks.ROOT.resolve("compliance-packs/common-controls/sample.json")));
    change.accept(library);
    return ControlLibrary.validate(
            "sample.json", library, new PackSchemas(), id -> PACKS.getOrDefault(id, Map.of()))
        .stream()
        .map(Issue::code)
        .toList();
  }

  private static ObjectNode mapping(ObjectNode library, int no) {
    return (ObjectNode) library.at("/controls/0/mappings/" + no);
  }

  @Test
  void theSampleLibraryPasses() throws Exception {
    assertThat(codes(l -> {})).isEmpty();
  }

  @Test
  void requirementsMustBeKnownInEveryVersionMeant() throws Exception {
    assertThat(codes(l -> mapping(l, 0).put("requirementId", "SDS-9.9")))
        .containsExactly("UNKNOWN_REQUIREMENT");
    assertThat(codes(l -> mapping(l, 1).put("packVersions", ">=1.0.0 <2.0.0")))
        .containsExactly("UNKNOWN_REQUIREMENT");
    assertThat(codes(l -> mapping(l, 1).put("packVersions", ">=3.0.0")))
        .containsExactly("UNKNOWN_PACK");
    assertThat(codes(l -> mapping(l, 1).put("packId", "sds-3"))).containsExactly("UNKNOWN_PACK");
    assertThat(codes(l -> mapping(l, 1).put("packVersions", "latest")))
        .containsExactly("VERSION_RANGE");
  }

  @Test
  void aControlNeedsTwoStandardsAndNamesEachRequirementOnce() throws Exception {
    assertThat(
            codes(l -> {
              ArrayNode m = (ArrayNode) l.at("/controls/0/mappings");
              m.set(1, m.get(0).deepCopy());
            }))
        .containsExactlyInAnyOrder("DUPLICATE_ID", "ONE_STANDARD");
    assertThat(codes(l -> ((ArrayNode) l.path("controls")).add(l.at("/controls/0").deepCopy())))
        .containsExactly("DUPLICATE_ID");
  }

  @Test
  void twoPeopleOtherThanTheAuthorApprove() throws Exception {
    assertThat(codes(l -> ((ArrayNode) l.at("/approval/approvers")).remove(1))).isNotEmpty();
    assertThat(
            codes(l ->
                ((ObjectNode) l.at("/approval/approvers/0"))
                    .set("principalId", l.at("/approval/authoredBy"))))
        .containsExactly("APPROVERS");
    assertThat(codes(l -> ((ObjectNode) l.path("approval")).put("status", "draft"))).isNotEmpty();
  }

  @Test
  void aFieldThatClaimsMoreIsRefused() throws Exception {
    assertThat(codes(l -> mapping(l, 0).put("satisfies", true))).containsExactly("SCHEMA");
  }
}
