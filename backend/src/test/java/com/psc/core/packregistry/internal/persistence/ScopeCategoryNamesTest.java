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

  @Test
  void theIdentifierTellsEqualNamesApart() {
    assertThat(
            PackQueries.named(
                List.of(
                    category("a", "Server"),
                    category("b", "server "),
                    category("c", "Till"),
                    category("d", " "))))
        .extracting(ScopeCategory::label)
        .containsExactly("Server (a)", "server  (b)", "Till", "d");
  }
}
