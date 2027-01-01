package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore;
import com.psc.core.evidence.internal.persistence.FieldworkStore;
import com.psc.core.evidence.internal.persistence.FieldworkStore.Procedure;
import com.psc.core.evidence.internal.persistence.FieldworkStore.Row;
import com.psc.core.evidence.internal.persistence.FieldworkStore.Standing;
import com.psc.core.identityaccess.Members;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Interviews that were held and things that were watched (FR-EVP-02). A record changes no result
 * and no status; the coverage counts it. As for notes, every assessor may record one: that they are
 * qualified for the standard is checked when they sign a report off.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class FieldworkService {

  private static final int MAX_AGE_YEARS = 2;

  /** What an assessor records. */
  record NewFieldwork(
      String method,
      LocalDate heldOn,
      String role,
      String summary,
      List<Procedure> procedures,
      UUID replaces) {

    NewFieldwork {
      procedures = List.copyOf(procedures);
    }
  }

  /** {@code replacedBy} and {@code withdrawnAt} are null while the record counts. */
  record FieldworkView(
      UUID fieldworkId,
      String method,
      String heldOn,
      String role,
      String summary,
      List<Procedure> procedures,
      String recordedBy,
      boolean mine,
      String createdAt,
      UUID replaces,
      UUID replacedBy,
      String withdrawnAt,
      String withdrawalReason) {

    FieldworkView {
      procedures = List.copyOf(procedures);
    }
  }

  private final FieldworkStore store;
  private final EvidencePlanStore plans;
  private final VersionLookup versions;
  private final WrittenTexts texts;
  private final Members members;
  private final AuditLog audit;
  private final Clock clock;

  FieldworkService(
      FieldworkStore store,
      EvidencePlanStore plans,
      VersionLookup versions,
      WrittenTexts texts,
      Members members,
      AuditLog audit,
      Clock clock) {
    this.store = store;
    this.plans = plans;
    this.versions = versions;
    this.texts = texts;
    this.members = members;
    this.audit = audit;
    this.clock = clock;
  }

  /** Also for a repeated request, whose stored answer would skip the checks inside. */
  VersionContext requireVisible(UUID assessmentId) {
    return EvidenceService.visible(versions.current(assessmentId).orElse(null));
  }

  /** Newest first, with what was replaced. */
  Page<FieldworkView> list(UUID assessmentId, String requirementId, Integer limit, String cursor) {
    VersionContext version = requireVisible(assessmentId);
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    List<Row> rows =
        store.page(
            version.versionId(),
            requirementId,
            before == null ? null : before.time(),
            before == null ? null : before.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Row last = rows.get(size - 1);
      next = Cursors.encode(last.createdAt(), last.id());
    }
    Map<UUID, String> emails =
        members.emails(rows.stream().map(Row::recordedBy).collect(Collectors.toSet()));
    UUID me = me();
    return new Page<>(
        rows.stream()
            .map(r ->
                new FieldworkView(
                    r.id(),
                    r.method(),
                    r.heldOn().toString(),
                    r.role(),
                    r.summary(),
                    r.procedures(),
                    emails.get(r.recordedBy()),
                    r.recordedBy().equals(me),
                    r.createdAt().toInstant().toString(),
                    r.replaces(),
                    r.replacedBy(),
                    r.withdrawnAt() == null ? null : r.withdrawnAt().toInstant().toString(),
                    r.withdrawalReason()))
            .toList(),
        next);
  }

  Map<String, Object> record(UUID assessmentId, NewFieldwork f) {
    VersionContext version = requireVisible(assessmentId);
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    // One day more, because it is already tomorrow for some people.
    if (f.heldOn().isAfter(today.plusDays(1))
        || f.heldOn().isBefore(today.minusYears(MAX_AGE_YEARS))) {
      throw ApiException.badRequest(
          "INVALID_REQUEST", "The day lies in the future or more than two years ago");
    }
    texts.require(f.role(), f.summary());
    Set<Procedure> planned =
        plans.entries(version.versionId()).stream()
            .filter(e -> "planned".equals(e.state()) && e.entry().procedureId() != null)
            .map(e -> new Procedure(e.entry().requirementId(), e.entry().procedureId()))
            .collect(Collectors.toSet());
    List<Map<String, String>> unplanned =
        f.procedures().stream()
            .filter(p -> !planned.contains(p))
            .map(p ->
                Map.of(
                    "code",
                    "PROCEDURE_NOT_PLANNED",
                    "message",
                    "The evidence plan asks for no such testing procedure"))
            .distinct()
            .toList();
    if (!unplanned.isEmpty()) {
      throw ApiException.rejected("A testing procedure is not in the evidence plan", unplanned);
    }
    UUID me = me();
    if (f.replaces() != null) {
      store
          .find(f.replaces())
          .filter(r -> r.versionId().equals(version.versionId()) && r.method().equals(f.method()))
          .orElseThrow(ApiException::notFound)
          .requireOpenFor(me);
    }
    store.requireRoom(version.versionId(), me);
    UUID id = UUID.randomUUID();
    store.insert(
        id,
        version.versionId(),
        f.method(),
        f.heldOn(),
        f.role(),
        f.summary(),
        f.procedures(),
        f.replaces(),
        me);
    Map<String, String> details = new LinkedHashMap<>();
    details.put("assessmentId", assessmentId.toString());
    details.put("method", f.method());
    details.put("heldOn", f.heldOn().toString());
    details.put("procedures", Integer.toString(f.procedures().size()));
    if (f.replaces() != null) {
      details.put("replaces", f.replaces().toString());
    }
    audit.record(
        "recordFieldwork", AuditOutcome.SUCCESS, "fieldwork_record", id.toString(), details);
    return Map.of("fieldworkId", id.toString());
  }

  /** Also for a repeated request. */
  VersionContext requireRecordVisible(UUID fieldworkId) {
    return visible(store.find(fieldworkId).orElseThrow(ApiException::notFound));
  }

  /** The record stays in the list and no longer counts; what it replaced does not come back. */
  Map<String, Object> withdraw(UUID fieldworkId, String reason) {
    Standing record = store.find(fieldworkId).orElseThrow(ApiException::notFound);
    VersionContext version = visible(record);
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    record.requireOpenFor(me());
    texts.require(reason);
    store.withdraw(fieldworkId, version.versionId(), reason, me());
    audit.record(
        "withdrawFieldwork",
        AuditOutcome.SUCCESS,
        "fieldwork_record",
        fieldworkId.toString(),
        Map.of("assessmentId", version.assessmentId().toString(), "method", record.method()));
    return Map.of("fieldworkId", fieldworkId.toString());
  }

  private VersionContext visible(Standing record) {
    return EvidenceService.visible(versions.byId(record.versionId()).orElse(null));
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
