package com.psc.core.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The release-gate report: counts, the pass rule and the per-gate files. */
class GateReportTest {

  private static final Instant AT = Instant.parse("2026-12-22T00:00:00Z");

  @TempDir Path dir;

  @Test
  void aGatePassesOnlyWhenSomethingRanAndNothingFailed() {
    GateReport report = new GateReport();
    report.record(new int[] {1, 3}, new GateReport.Entry("A", "a()", "passed", 5));
    report.record(new int[] {1}, new GateReport.Entry("A", "b()", "skipped", 0));
    report.record(new int[] {3}, new GateReport.Entry("B", "c()", "failed", 7));
    JsonNode one = report.render(1, "full", AT);
    assertThat(one.path("passed").asBoolean()).isTrue();
    assertThat(one.path("counts").path("passed").asLong()).isEqualTo(1);
    assertThat(one.path("counts").path("skipped").asLong()).isEqualTo(1);
    assertThat(one.path("selection").asString()).isEqualTo("full");
    assertThat(report.render(3, "full", AT).path("passed").asBoolean()).isFalse();
    GateReport skippedOnly = new GateReport();
    skippedOnly.record(new int[] {19}, new GateReport.Entry("C", "d()", "skipped", 0));
    assertThat(skippedOnly.render(19, "full", AT).path("passed").asBoolean()).isFalse();
    assertThatThrownBy(
            () -> report.record(new int[] {1}, new GateReport.Entry("A", "e()", "maybe", 0)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void oneFilePerGateThatRan() throws Exception {
    GateReport report = new GateReport();
    report.record(new int[] {1, 19}, new GateReport.Entry("A", "a()", "passed", 1));
    assertThat(report.write(dir, "filtered", AT)).containsExactly(1, 19);
    JsonNode written =
        JsonMapper.builder().build().readTree(Files.readString(dir.resolve("gate-19.json")));
    assertThat(written.path("gate").asInt()).isEqualTo(19);
    assertThat(written.path("selection").asString()).isEqualTo("filtered");
    assertThat(written.path("tests").get(0).path("test").asString()).isEqualTo("a()");
    assertThat(Files.exists(dir.resolve("gate-3.json"))).isFalse();
  }
}
