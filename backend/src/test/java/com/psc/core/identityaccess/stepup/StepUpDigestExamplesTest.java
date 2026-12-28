package com.psc.core.identityaccess.stepup;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import java.io.File;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The portal's tests read the same file, so both sides compute the same digest (ADR-0032 §4). */
class StepUpDigestExamplesTest {

  private static final File EXAMPLES =
      new File("../documentation/architecture/api/step-up-digest-examples.json");

  @Test
  void coreComputesTheDigestsOfTheExamples() {
    JsonMapper json = JsonMapper.builder().build();
    JsonNode cases = json.readTree(EXAMPLES).path("cases");
    assertThat(cases.size()).isEqualTo(4);
    for (JsonNode example : cases) {
      StepUpBinding binding =
          new StepUpBinding(
              example.path("action").asString(),
              example.path("resourceType").asString(),
              example.path("resourceId").asString(),
              example.path("body"));
      assertThat(binding.digest(json)).isEqualTo(example.path("digest").asString());
    }
  }
}
