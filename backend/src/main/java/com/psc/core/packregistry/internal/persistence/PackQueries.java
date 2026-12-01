package com.psc.core.packregistry.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.stereotype.Component;

/** Reads for the customer API: packs the active tenant is entitled to (RLS on entitlements). */
@Component
public class PackQueries {

  /** One version row with its advisories, flattened. */
  public record VersionRow(
      String packId,
      String name,
      String version,
      String state,
      String severity,
      String description,
      OffsetDateTime raisedAt) {}

  private final TenantJdbc jdbc;

  PackQueries(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public List<VersionRow> entitledVersions() {
    return jdbc.sql(
            "SELECT p.pack_id, p.name, v.pack_version, v.state, a.severity, a.description, a.raised_at"
                + " FROM pack_entitlement e"
                + " JOIN compliance_pack p ON p.pack_id = e.pack_id"
                + " JOIN pack_version v ON v.pack_id = p.pack_id"
                + " LEFT JOIN pack_advisory a ON a.pack_version_id = v.id"
                + " ORDER BY p.pack_id, v.installed_at, a.raised_at")
        .query((rs, n) ->
            new VersionRow(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getObject(7, OffsetDateTime.class)))
        .list();
  }
}
