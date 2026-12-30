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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link TestCatalogue} from the pinned pack and the tool register. */
@Service
class TestCatalogueService implements TestCatalogue {

  private static final Set<String> HARMLESS = Set.of("passive", "non_destructive_active");

  private final PackCatalogue packs;
  private final ToolStore tools;
  private final boolean zapLoaded;

  TestCatalogueService(
      PackCatalogue packs,
      ToolStore tools,
      @Value("${psc.testing.zap-loaded:false}") boolean zapLoaded) {
    this.packs = packs;
    this.tools = tools;
    this.zapLoaded = zapLoaded;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<CatalogueTest> tests(UUID packVersionId) {
    Map<String, ToolRow> register = tools.all();
    return packs.testDefinitions(packVersionId).stream().map(d -> test(d, register)).toList();
  }

  private CatalogueTest test(TestDefinition definition, Map<String, ToolRow> register) {
    List<TestProfile> profiles =
        HARMLESS.contains(definition.safetyClass())
            ? definition.profiles().stream().filter(p -> !p.intrusive()).toList()
            : List.of();
    List<ToolRow> known =
        definition.tools().stream().map(register::get).filter(Objects::nonNull).toList();
    Tool tool =
        known.stream()
            .filter(t -> offReason(t) == null)
            .findFirst()
            .map(t -> new Tool(t.toolId(), t.name(), t.version(), t.image()))
            .orElse(null);
    String unavailable = null;
    if (profiles.isEmpty()) {
      unavailable = "Only harmless tests are offered";
    } else if (tool == null) {
      unavailable =
          known.isEmpty()
              ? "The platform has no tool for this test"
              : known.getFirst().name() + ": " + offReason(known.getFirst());
    }
    return new CatalogueTest(definition, unavailable == null ? tool : null, profiles, unavailable);
  }

  /** Its image is large and loaded by a command of its own; without it the test is blocked. */
  private String offReason(ToolRow tool) {
    return tool.offReason() == null && "zap".equals(tool.toolId()) && !zapLoaded
        ? "The program is not loaded on this machine"
        : tool.offReason();
  }
}
