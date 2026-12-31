package com.psc.core.packregistry.internal.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.packregistry.PackCatalogue.ScopeCategory;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Two kinds of components can always be told apart, also in packs from before the SDK's check. */
class ScopeCategoryNamesTest {

  private static ScopeCategory category(String id, String label) {
    return new ScopeCategory(id, label, "in", true, false);
  }

  private static List<String> labels(ScopeCategory... declared) {
    return PackQueries.named(List.of(declared)).stream().map(ScopeCategory::label).toList();
  }

  @Test
  void clearNamesStayAsTheyAre() {
    assertThat(labels(category("a", "Till"), category("b", "Web server")))
        .containsExactly("Till", "Web server");
  }

  @Test
  void theIdentifierTellsDoubtfulNamesApart() {
    assertThat(
            labels(category("a", "Server"), category("b", "server"), category("c", "Server (a)")))
        .containsExactly("Server (a)", "server (b)", "Server (a) (c)");
    assertThat(labels(category("a", "Ser\u200bver"), category("b", "Server")))
        .hasSize(2)
        .allMatch(l -> l.endsWith("(a)") || l.endsWith("(b)"));
    assertThat(labels(category("a", "Caf\u00e9"), category("b", "Cafe\u0301")))
        .allMatch(l -> l.endsWith("(a)") || l.endsWith("(b)"));
    assertThat(labels(category("a", " "), category("b", "Server")))
        .containsExactly("  (a)", "Server (b)");
  }
}
