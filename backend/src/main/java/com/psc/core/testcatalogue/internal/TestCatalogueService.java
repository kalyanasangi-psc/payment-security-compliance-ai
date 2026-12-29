package com.psc.core.testcatalogue.internal;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.TestDefinition;
import com.psc.core.packregistry.PackCatalogue.TestProfile;
import com.psc.core.testcatalogue.TestCatalogue;
import com.psc.core.testcatalogue.internal.persistence.ToolStore;
import com.psc.core.testcatalogue.internal.persistence.ToolStore.ToolRow;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link TestCatalogue} from the pinned pack and the tool register. */
@Service
class TestCatalogueService implements TestCatalogue {

  private static final Set<String> HARMLESS = Set.of("passive", "non_destructive_active");

  private final PackCatalogue packs;
  private final ToolStore tools;

  TestCatalogueService(PackCatalogue packs, ToolStore tools) {
    this.packs = packs;
    this.tools = tools;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<CatalogueTest> tests(UUID packVersionId) {
    Map<String, ToolRow> register = tools.all();
    return packs.testDefinitions(packVersionId).stream().map(d -> test(d, register)).toList();
  }

  private static CatalogueTest test(TestDefinition definition, Map<String, ToolRow> register) {
    List<TestProfile> profiles =
        HARMLESS.contains(definition.safetyClass())
            ? definition.profiles().stream().filter(p -> !p.intrusive()).toList()
            : List.of();
    List<ToolRow> known =
        definition.tools().stream().map(register::get).filter(Objects::nonNull).toList();
    Tool tool =
        known.stream()
            .filter(t -> t.offReason() == null)
            .findFirst()
            .map(t -> new Tool(t.toolId(), t.name()))
            .orElse(null);
    String unavailable = null;
    if (profiles.isEmpty()) {
      unavailable = "Only harmless tests are offered";
    } else if (tool == null) {
      unavailable =
          known.isEmpty()
              ? "The platform has no tool for this test"
              : known.getFirst().name() + ": " + known.getFirst().offReason();
    }
    return new CatalogueTest(definition, unavailable == null ? tool : null, profiles, unavailable);
  }
}
