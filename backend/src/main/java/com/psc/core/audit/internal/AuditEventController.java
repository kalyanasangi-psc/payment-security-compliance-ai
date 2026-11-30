package com.psc.core.audit.internal;

import com.psc.core.audit.internal.persistence.AuditQueries;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Audit read API (listAuditEvents). */
@RestController
@RequestMapping("/api/v1/audit-events")
class AuditEventController {

  private final AuditQueries queries;

  AuditEventController(AuditQueries queries) {
    this.queries = queries;
  }

  @GetMapping
  @Authz("listAuditEvents")
  @Transactional(readOnly = true)
  public Page<AuditQueries.Row> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Scopes.requireTenantWide();
    int size = Cursors.limit(limit);
    List<AuditQueries.Row> rows = queries.page(Cursors.decodeLong(cursor).orElse(null), size);
    if (rows.size() > size) {
      return new Page<>(
          rows.subList(0, size), Cursors.encode(Long.toString(rows.get(size - 1).seq())));
    }
    return new Page<>(rows, null);
  }
}
