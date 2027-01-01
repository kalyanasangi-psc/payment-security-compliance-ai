package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.Entry;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.NewEntry;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.transition.CustomerFacts;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The evidence plan for people (FR-EVP-01/02): reading it, and saying who and which component. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class EvidencePlanService {

  /**
   * {@code unknown} names the attributes of FR-EVP-01 that nobody and nothing says. An owner who
   * may no longer deliver counts as unknown.
   */
  record EntryView(
      UUID evidencePlanEntryId,
      String standard,
      String requirementId,
      String procedureId,
      String definitionId,
      String evidenceType,
      List<String> sources,
      List<String> targetComponentTypes,
      String targetComponent,
      UUID ownerUserId,
      List<String> methods,
      String frequency,
      String coverage,
      Integer validityDays,
      Boolean reviewRequired,
      String reviewerRole,
      List<String> unknown,
      String state,
      String etag) {

    EntryView {
      sources = List.copyOf(sources);
      targetComponentTypes = List.copyOf(targetComponentTypes);
      methods = List.copyOf(methods);
      unknown = List.copyOf(unknown);
    }
  }

  /** {@code planned} is false while the version has no plan, so that an empty list is no answer. */
  record PlanPage(boolean planned, List<EntryView> items, String nextCursor) {

    PlanPage {
      items = List.copyOf(items);
    }
  }

  /** As in the discovery: no address of a cloud resource, and nothing that needs escaping. */
  private static final Pattern COMPONENT_NAME =
      Pattern.compile("^(?![Aa][Rr][Nn]:)[A-Za-z0-9](?:[A-Za-z0-9 ._:-]{0,126}[A-Za-z0-9._:-])?$");

  private final EvidencePlanStore store;
  private final VersionLookup versions;
  private final EvidenceRequestService requests;
  private final CustomerFacts customer;
  private final Guardrails guardrails;
  private final AuditLog audit;

  EvidencePlanService(
      EvidencePlanStore store,
      VersionLookup versions,
      EvidenceRequestService requests,
      CustomerFacts customer,
      Guardrails guardrails,
      AuditLog audit) {
    this.store = store;
    this.versions = versions;
    this.requests = requests;
    this.customer = customer;
    this.guardrails = guardrails;
    this.audit = audit;
  }

  PlanPage list(
      UUID assessmentId, String requirementId, String state, Integer limit, String cursor) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    After after = after(cursor);
    List<Entry> rows =
        store.page(
            version.versionId(),
            requirementId,
            state,
            EvidenceService.onlyContributes(context) ? me : null,
            after == null ? null : after.ordinal(),
            after == null ? null : after.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Entry last = rows.get(size - 1);
      next = Cursors.encode(last.planned().ordinal() + "|" + last.id());
    }
    Set<UUID> mayDeliver = mayDeliver(rows, version);
    return new PlanPage(
        store.planned(version.versionId()),
        rows.stream().map(e -> view(e, mayDeliver)).toList(),
        next);
  }

  /** Before a repeated request is answered: who no longer sees the entry gets 404 then too. */
  void requireVisible(UUID id) {
    Entry entry = store.find(id).orElseThrow(ApiException::notFound);
    EvidenceService.visible(versions.byId(entry.versionId()).orElse(null));
  }

  /** Null leaves a value as it is. */
  EntryView assign(UUID id, String ifMatch, UUID ownerUserId, String targetComponent) {
    if (ownerUserId == null && targetComponent == null) {
      throw ApiException.badRequest("INVALID_REQUEST", "Name an owner or a component");
    }
    Entry seen = store.find(id).orElseThrow(ApiException::notFound);
    VersionContext version = EvidenceService.visible(versions.byId(seen.versionId()).orElse(null));
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    Entry entry = store.lock(id).orElseThrow(ApiException::notFound);
    if (!etag(entry).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED,
          "PRECONDITION_FAILED",
          "The entry changed since it was read");
    }
    if ("cancelled".equals(entry.state())) {
      throw ApiException.conflict(
          "PLAN_ENTRY_CANCELLED", "The requirement is approved as not applicable");
    }
    UUID owner = ownerUserId == null ? entry.ownerUserId() : ownerUserId;
    if (!Objects.equals(owner, entry.ownerUserId())) {
      requests.requireOwner(owner, version);
    }
    String component =
        targetComponent == null
            ? entry.targetComponent()
            : component(version.versionId(), targetComponent);
    if (Objects.equals(owner, entry.ownerUserId())
        && Objects.equals(component, entry.targetComponent())) {
      return view(entry, mayDeliver(List.of(entry), version));
    }
    store.assign(id, owner, component);
    Map<String, String> details = new LinkedHashMap<>();
    details.put("assessmentId", version.assessmentId().toString());
    details.put("requirementId", entry.planned().requirementId());
    if (!Objects.equals(owner, entry.ownerUserId())) {
      details.put("previousOwnerUserId", String.valueOf(entry.ownerUserId()));
      details.put("ownerUserId", owner.toString());
    }
    if (!Objects.equals(component, entry.targetComponent())) {
      details.put("previousTargetComponent", String.valueOf(entry.targetComponent()));
      details.put("targetComponent", component);
    }
    audit.record(
        "assignEvidencePlanEntry",
        AuditOutcome.SUCCESS,
        "evidence_plan_entry",
        id.toString(),
        details);
    Entry now = store.find(id).orElseThrow();
    return view(now, mayDeliver(List.of(now), version));
  }

  private Set<UUID> mayDeliver(List<Entry> entries, VersionContext version) {
    return entries.stream().allMatch(e -> e.ownerUserId() == null)
        ? Set.of()
        : requests.mayDeliver(version);
  }

  /** The component as it is already known here, whatever the capitals, so that it is one thing. */
  private String component(UUID versionId, String named) {
    if (!COMPONENT_NAME.matcher(named).matches()) {
      throw ApiException.badRequest(
          "INVALID_REQUEST", "Name the component with letters, digits, spaces and . _ : - only");
    }
    List<Map<String, String>> violations = guardrails.freeText(named);
    if (!violations.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", violations);
    }
    return Stream.concat(
            customer.components(versionId).keySet().stream(), store.components(versionId).stream())
        .filter(named::equalsIgnoreCase)
        .findFirst()
        .orElse(named);
  }

  private record After(int ordinal, UUID id) {}

  private static After after(String cursor) {
    return Cursors.decode(cursor)
        .map(value -> {
          try {
            String[] parts = value.split("\\|", -1);
            if (parts.length == 2) {
              return new After(Integer.parseInt(parts[0]), UUID.fromString(parts[1]));
            }
          } catch (IllegalArgumentException e) {
            // answered below
          }
          throw ApiException.badRequest("INVALID_CURSOR", "cursor is not valid");
        })
        .orElse(null);
  }

  private static EntryView view(Entry e, Set<UUID> mayDeliver) {
    NewEntry p = e.planned();
    return new EntryView(
        e.id(),
        p.standard(),
        p.requirementId(),
        p.procedureId(),
        p.definitionId(),
        p.evidenceType(),
        p.sources(),
        p.targetComponentTypes(),
        e.targetComponent(),
        e.ownerUserId(),
        p.methods(),
        p.frequency(),
        p.coverage(),
        p.validityDays(),
        p.reviewRequired(),
        p.reviewerRole(),
        unknown(e, mayDeliver),
        e.state(),
        etag(e));
  }

  /** The requirement is always known: there is no entry without one. */
  private static List<String> unknown(Entry e, Set<UUID> mayDeliver) {
    NewEntry p = e.planned();
    List<String> unknown = new ArrayList<>();
    unless(p.standard() != null, "standard", unknown);
    unless(p.procedureId() != null, "procedure", unknown);
    unless(p.evidenceType() != null, "evidence_type", unknown);
    unless(!p.sources().isEmpty(), "source", unknown);
    // The kind of component is an answer too, until somebody names one.
    unless(
        e.targetComponent() != null || !p.targetComponentTypes().isEmpty(),
        "target_component",
        unknown);
    unless(e.ownerUserId() != null && mayDeliver.contains(e.ownerUserId()), "owner", unknown);
    unless(!p.methods().isEmpty(), "method", unknown);
    unless(p.frequency() != null, "frequency", unknown);
    unless(p.coverage() != null, "coverage", unknown);
    unless(p.validityDays() != null, "validity", unknown);
    unless(p.reviewRequired() != null, "review_need", unknown);
    return unknown;
  }

  private static void unless(boolean known, String attribute, List<String> unknown) {
    if (!known) {
      unknown.add(attribute);
    }
  }

  private static String etag(Entry e) {
    return "\"ep-" + e.rowVersion() + "\"";
  }
}
