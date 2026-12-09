package com.psc.core.packregistry.internal;

import com.psc.core.packregistry.internal.persistence.PackQueries;
import com.psc.core.packregistry.internal.persistence.PackQueries.VersionRow;
import com.psc.core.shared.security.Authz;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** listEntitledPacks: packs the active tenant may use, with versions, states and advisories. */
@RestController
class PacksController {

  /** OpenAPI PackSummary. */
  record PackSummary(String packId, String name, List<VersionView> versions) {}

  /** A pack version with its advisories. */
  record VersionView(String version, String state, List<AdvisoryView> advisories) {}

  /** An advisory on a pack version. */
  record AdvisoryView(String severity, String description, OffsetDateTime raisedAt) {}

  private final PackQueries queries;

  PacksController(PackQueries queries) {
    this.queries = queries;
  }

  @GetMapping("/api/v1/packs")
  @Authz("listEntitledPacks")
  @Transactional(readOnly = true)
  public List<PackSummary> list() {
    Map<String, PackSummary> packs = new LinkedHashMap<>();
    Map<String, VersionView> versions = new LinkedHashMap<>();
    for (VersionRow row : queries.entitledVersions()) {
      PackSummary pack =
          packs.computeIfAbsent(
              row.packId(), id -> new PackSummary(id, row.name(), new ArrayList<>()));
      VersionView version =
          versions.computeIfAbsent(
              row.packId() + "@" + row.version(),
              k -> {
                VersionView v = new VersionView(row.version(), row.state(), new ArrayList<>());
                pack.versions().add(v);
                return v;
              });
      if (row.severity() != null) {
        version
            .advisories()
            .add(new AdvisoryView(row.severity(), row.description(), row.raisedAt()));
      }
    }
    return List.copyOf(packs.values());
  }
}
