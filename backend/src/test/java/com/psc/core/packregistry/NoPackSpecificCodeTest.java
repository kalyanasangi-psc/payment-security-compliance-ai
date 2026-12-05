package com.psc.core.packregistry;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * FR-PACK-08: the platform has no standard-specific code. Production sources of Core and the SDK
 * must not name any pack, standard or source-register entry.
 */
class NoPackSpecificCodeTest {

  private static final Pattern SPECIFIC =
      Pattern.compile("(?i)\\bsds-?\\d|\\bsds2\\b|\\bpci\\b|pci[-_ ]?dss|src-(sds|pci)");

  @Test
  void productionSourcesNameNoPackOrStandard() throws IOException {
    List<String> hits = new ArrayList<>();
    for (Path root : List.of(Path.of("src/main"), Path.of("../compliance-pack-sdk/src/main"))) {
      try (Stream<Path> files = Files.walk(root)) {
        for (Path file :
            files
                .filter(Files::isRegularFile)
                // OS metadata such as .DS_Store is not source.
                .filter(f -> !f.getFileName().toString().startsWith("."))
                .toList()) {
          List<String> lines = Files.readAllLines(file);
          for (int i = 0; i < lines.size(); i++) {
            if (SPECIFIC.matcher(lines.get(i)).find()) {
              hits.add(file + ":" + (i + 1));
            }
          }
        }
      }
    }
    assertThat(hits).isEmpty();
  }
}
