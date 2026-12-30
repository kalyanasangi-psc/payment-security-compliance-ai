package com.psc.core.testcatalogue.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The tool register (V37): platform data without a tenant. */
@Component
public class ToolStore {

  /** {@code offReason} is null for a tool that is switched on. */
  public record ToolRow(String toolId, String name, String offReason) {}

  private final TenantJdbc jdbc;

  ToolStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Map<String, ToolRow> all() {
    return jdbc
        .sql("SELECT tool_id, name, off_reason FROM security_tool")
        .query((rs, n) ->
            new ToolRow(rs.getString("tool_id"), rs.getString("name"), rs.getString("off_reason")))
        .list()
        .stream()
        .collect(Collectors.toUnmodifiableMap(ToolRow::toolId, t -> t));
  }
}
