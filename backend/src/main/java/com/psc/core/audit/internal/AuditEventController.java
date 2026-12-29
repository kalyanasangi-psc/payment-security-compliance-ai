package com.psc.core.audit.internal;

import com.psc.core.audit.internal.persistence.AuditQueries;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Audit read API (listAuditEvents). */
@RestController
@RequestMapping("/api/v1/audit-events")
class AuditEventController {

  private static final Pattern ACTION = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,99}");
  private static final Set<String> OUTCOMES = Set.of("success", "denied", "failure");

  private final AuditQueries queries;

  AuditEventController(AuditQueries queries) {
    this.queries = queries;
  }

  @GetMapping
  @Authz("listAuditEvents")
  @Transactional(readOnly = true)
  public Page<AuditQueries.Row> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) UUID actorUserId,
      @RequestParam(required = false) String action,
      @RequestParam(required = false) String outcome,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to) {
    Scopes.requireTenantWide();
    int size = Cursors.limit(limit);
    if ((action != null && !ACTION.matcher(action).matches())
        || (outcome != null && !OUTCOMES.contains(outcome))) {
      throw invalid();
    }
    AuditQueries.Filter filter =
        new AuditQueries.Filter(actorUserId, action, outcome, time(from), time(to));
    List<AuditQueries.Row> rows =
        queries.page(filter, Cursors.decodeLong(cursor).orElse(null), size);
    if (rows.size() > size) {
      return new Page<>(
          rows.subList(0, size), Cursors.encode(Long.toString(rows.get(size - 1).seq())));
    }
    return new Page<>(rows, null);
  }

  private static OffsetDateTime time(String value) {
    if (value == null) {
      return null;
    }
    try {
      OffsetDateTime time = OffsetDateTime.parse(value);
      if (time.getYear() < 1970 || time.getYear() > 9999) {
        throw invalid(); // Java reads years that PostgreSQL refuses.
      }
      return time;
    } catch (DateTimeParseException e) {
      throw invalid();
    }
  }

  private static ApiException invalid() {
    return ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
  }
}
