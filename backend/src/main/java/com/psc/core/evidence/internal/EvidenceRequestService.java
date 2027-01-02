package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commoncontrols.CommonControls.Match;
import com.psc.core.evidence.internal.EvidenceRequestController.Also;
import com.psc.core.evidence.internal.SharedEvidenceService.CommonView;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore.Request;
import com.psc.core.identityaccess.Members;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Requests for evidence a pack version defines (FR-EVP-03/04), in the caller's scope. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class EvidenceRequestService {

  /** Who can ask linked assessments' owners for evidence too, or offer it there. */
  private static final Set<Role> MAY_SHARE =
      Set.of(
          Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.INTERNAL_ASSESSOR);

  /** Who may upload, and so may own a request; the same roles as the action createUpload. */
  static final Set<Role> MAY_OWN =
      Set.of(
          Role.ORG_ADMIN,
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.EVIDENCE_CONTRIBUTOR,
          Role.INTERNAL_ASSESSOR);

  /** What the pack asks for; the counts are null for who only contributes. */
  record DefinitionView(
      String definitionId,
      String title,
      List<String> requirementIds,
      String evidenceType,
      String frequency,
      Integer validityDays,
      Integer acceptedEvidence,
      Boolean requested,
      List<CommonView> alsoFor) {

    DefinitionView {
      alsoFor = List.copyOf(alsoFor);
      requirementIds = List.copyOf(requirementIds);
    }
  }

  record RequestView(
      UUID evidenceRequestId,
      String definitionId,
      String title,
      List<String> requirementIds,
      UUID ownerUserId,
      boolean ownedByMe,
      LocalDate dueDate,
      String status,
      String blockedReason,
      int acceptedUploads,
      boolean versionClosed,
      String createdAt,
      String etag) {

    RequestView {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** Somebody who can be asked; no roles, scope or other details of a member. */
  record OwnerView(UUID userId, String email) {}

  /** The changes of a PATCH; null = unchanged. */
  record Changes(UUID ownerUserId, LocalDate dueDate, String status, String blockedReason) {}

  private final EvidenceRequestStore store;
  private final SharedEvidenceService shared;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final CoreTransitions transitions;
  private final Members members;
  private final AuditLog audit;
  private final Outbox outbox;
  private final EvidencePlans plans;
  private final RequirementStatuses statuses;

  EvidenceRequestService(
      EvidenceRequestStore store,
      SharedEvidenceService shared,
      VersionLookup versions,
      PackCatalogue catalogue,
      CoreTransitions transitions,
      Members members,
      AuditLog audit,
      Outbox outbox,
      EvidencePlans plans,
      RequirementStatuses statuses) {
    this.store = store;
    this.shared = shared;
    this.versions = versions;
    this.catalogue = catalogue;
    this.transitions = transitions;
    this.members = members;
    this.audit = audit;
    this.outbox = outbox;
    this.plans = plans;
    this.statuses = statuses;
  }

  List<DefinitionView> definitions(UUID assessmentId) {
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    boolean contributor = EvidenceService.onlyContributes(TenantContextHolder.require());
    // The names of linked assessments: only for those who can ask for or offer something there.
    boolean mayShare = TenantContextHolder.require().roles().stream().anyMatch(MAY_SHARE::contains);
    Set<String> open =
        store.open(version.versionId()).stream()
            .map(Request::definitionId)
            .collect(Collectors.toSet());
    return requestable(version).stream()
        .map(d ->
            new DefinitionView(
                d.definitionId(),
                d.title(),
                d.requirementIds(),
                d.evidenceType(),
                d.frequency(),
                d.validityDays(),
                contributor
                    ? null
                    : store.acceptedEvidence(version.versionId(), d.requirementIds()),
                contributor ? null : open.contains(d.definitionId()),
                !mayShare
                    ? List.of()
                    : shared.common(version, d.requirementIds(), null).stream()
                        .map(SharedEvidenceService::view)
                        .toList()))
        .toList();
  }

  /** Whom {@link #requireOwner} accepts for this assessment. */
  List<OwnerView> owners(UUID assessmentId) {
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    return eligible(version).map(c -> new OwnerView(c.member().userId(), c.email())).toList();
  }

  Set<UUID> mayDeliver(VersionContext version) {
    return eligible(version).map(c -> c.member().userId()).collect(Collectors.toSet());
  }

  private Stream<Members.Contact> eligible(VersionContext version) {
    return members.activeContacts(version.productId(), MAY_OWN).stream()
        .filter(c -> mayOwn(c.member(), version));
  }

  /** Asks a member for evidence. Returns the request's id, all the idempotency record keeps. */
  Map<String, Object> create(
      UUID assessmentId,
      String definitionId,
      UUID ownerUserId,
      LocalDate dueDate,
      boolean despiteExisting,
      List<Also> alsoFor) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // Before any requirement is locked, like the transitions do.
    plans.prepare(version.versionId());
    EvidenceDefinition definition =
        requestable(version).stream()
            .filter(d -> d.definitionId().equals(definitionId))
            .findFirst()
            .orElseThrow(() ->
                refused("UNKNOWN_DEFINITION", "The compliance pack does not define this evidence"));
    return ask(version, definition, ownerUserId, dueDate, despiteExisting, alsoFor, me);
  }

  /**
   * Asks for what the plan names and nobody asked for, offered or recorded as missing, a few at a
   * time; for an assessment Core leads. The one the plan names is asked, otherwise whoever had Core
   * lead. Returns how many.
   */
  int askForPlanned(UUID assessmentId, UUID versionId, int limit, LocalDate dueDate) {
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    if (!version.versionId().equals(versionId)) {
      return 0;
    }
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    plans.prepare(version.versionId());
    Set<String> asked = store.everAsked(version.versionId());
    Map<String, UUID> owners = store.plannedOwners(version.versionId());
    Set<String> evidenced = store.evidenced(version.versionId());
    // Nobody asked and that is fine: somebody recorded with a reason that it is missing.
    Set<String> missing = store.notRequested(version.versionId());
    missing.removeAll(statuses.evidenceNotRequested(version.versionId()));
    Set<UUID> may = null;
    int count = 0;
    List<EvidenceDefinition> all = requestable(version);
    // Where the standard wants several kinds, a file does not say of which it is: all are asked
    // for.
    Map<String, Long> kinds =
        all.stream()
            .flatMap(d -> d.requirementIds().stream())
            .collect(Collectors.groupingBy(r -> r, Collectors.counting()));
    for (EvidenceDefinition definition : all) {
      if (count == limit) {
        break;
      }
      // One kind of evidence can serve several requirements: each needs its own.
      boolean settled =
          definition.requirementIds().stream()
              .allMatch(r -> missing.contains(r) || evidenced.contains(r) && kinds.get(r) == 1);
      if (asked.contains(definition.definitionId()) || settled) {
        continue;
      }
      if (may == null) {
        may = mayDeliver(version);
      }
      UUID planned = owners.get(definition.definitionId());
      UUID owner = planned != null && may.contains(planned) ? planned : me;
      ask(version, definition, owner, dueDate, true, List.of(), me);
      count++;
    }
    return count;
  }

  private Map<String, Object> ask(
      VersionContext version,
      EvidenceDefinition definition,
      UUID ownerUserId,
      LocalDate dueDate,
      boolean despiteExisting,
      List<Also> alsoFor,
      UUID me) {
    UUID assessmentId = version.assessmentId();
    String definitionId = definition.definitionId();
    requireOwner(ownerUserId, version);
    requireDue(dueDate);
    // Sorted, like every writer of several requirement rows, so that none waits for another in a
    // circle.
    for (String requirementId : new TreeSet<>(definition.requirementIds())) {
      transitions.lock(version, requirementId);
    }
    int existing = store.acceptedEvidence(version.versionId(), definition.requirementIds());
    if (existing > 0 && !despiteExisting) {
      throw ApiException.conflict(
          "EVIDENCE_EXISTS",
          "There is accepted evidence for these requirements already (" + existing + ")");
    }
    UUID id = UUID.randomUUID();
    store.insert(
        id,
        assessmentId,
        version.versionId(),
        definitionId,
        definition.requirementIds(),
        ownerUserId,
        dueDate,
        me);
    if (!alsoFor.isEmpty()) {
      List<Match> common = shared.common(version, definition.requirementIds(), null);
      for (Also also : alsoFor) {
        shared.addTarget(
            id, SharedEvidenceService.require(common, also.assessmentId(), also.definitionId()));
      }
    }
    for (String requirementId : new TreeSet<>(definition.requirementIds())) {
      transitions.recordEvidenceRequested(version, requirementId, me);
    }
    record(
        "createEvidenceRequest",
        id,
        Map.of(
            "assessmentId", assessmentId.toString(),
            "definitionId", definitionId,
            "ownerUserId", ownerUserId.toString(),
            "dueDate", dueDate.toString(),
            "existingEvidence", String.valueOf(existing),
            "alsoFor",
                alsoFor.stream()
                    .map(a -> a.assessmentId() + "/" + a.definitionId())
                    .collect(Collectors.joining(","))));
    announceOwner(id, version);
    return Map.of("evidenceRequestId", id.toString());
  }

  Page<RequestView> list(UUID assessmentId, Integer limit, String cursor) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    VersionContext version = EvidenceService.visible(versions.current(assessmentId).orElse(null));
    int size = Cursors.limit(limit);
    Cursors.DateKey after = Cursors.decodeDateKey(cursor).orElse(null);
    UUID onlyOwner = EvidenceService.onlyContributes(context) ? me : null;
    List<Request> rows =
        store.page(
            assessmentId,
            onlyOwner,
            after == null ? null : after.date(),
            after == null ? null : after.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      Request last = rows.get(size - 1);
      next = Cursors.encode(last.dueDate() + "|" + last.id());
    }
    Map<UUID, Map<String, EvidenceDefinition>> definitions = new HashMap<>();
    definitions.put(version.versionId(), byId(version));
    UUID open = version.immutable() ? null : version.versionId();
    return new Page<>(
        rows.stream()
            .map(r ->
                view(
                    r,
                    definitions.computeIfAbsent(
                        r.versionId(),
                        v -> byId(versions.byId(v).orElseThrow(ApiException::notFound))),
                    !r.versionId().equals(open)))
            .toList(),
        next);
  }

  RequestView get(UUID id) {
    Request request = usable(id);
    VersionContext version = versions.byId(request.versionId()).orElseThrow();
    return view(request, byId(version), version.immutable());
  }

  /** Changes owner, due date or status; {@code ifMatch} is the etag of the state it was read in. */
  RequestView update(UUID id, String ifMatch, Changes changes) {
    Request seen = usable(id);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow(ApiException::notFound);
    if (versions.lockShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    Request request = store.lock(id).orElseThrow(ApiException::notFound);
    if (!etag(request).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED,
          "PRECONDITION_FAILED",
          "The request changed since it was read");
    }
    UUID owner = changes.ownerUserId() == null ? request.ownerUserId() : changes.ownerUserId();
    if (!owner.equals(request.ownerUserId())) {
      requireOwner(owner, version);
    }
    LocalDate due = changes.dueDate() == null ? request.dueDate() : changes.dueDate();
    if (!due.equals(request.dueDate())) {
      requireDue(due);
    }
    String status = changes.status() == null ? request.status() : next(request, changes.status());
    String reason = null;
    if ("blocked".equals(status)) {
      reason = changes.blockedReason() == null ? request.blockedReason() : changes.blockedReason();
      if (reason == null || reason.isBlank()) {
        throw refused("REASON_REQUIRED", "Say why the evidence cannot be collected");
      }
      if (DlpRuleset.packaged().prohibited(reason)) {
        throw refused("PROHIBITED_CONTENT", "The reason contains data that must not be stored");
      }
    } else if (changes.blockedReason() != null) {
      throw refused("REASON_NOT_ALLOWED", "Only a blocked request has a reason");
    }
    boolean reasonChanged = !Objects.equals(reason, request.blockedReason());
    if (owner.equals(request.ownerUserId())
        && due.equals(request.dueDate())
        && status.equals(request.status())
        && !reasonChanged) {
      return get(id);
    }
    store.update(id, owner, due, status, reason);
    record(
        "updateEvidenceRequest",
        id,
        Map.of(
            "ownerUserId", owner.toString(),
            "dueDate", due.toString(),
            "previousStatus", request.status(),
            "status", status,
            "reasonChanged", String.valueOf(reasonChanged)));
    if (!owner.equals(request.ownerUserId())) {
      announceOwner(id, version);
    }
    return get(id);
  }

  /** The last id is whoever asks, so that they are not told about it. */
  private void announceOwner(UUID id, VersionContext version) {
    outbox.append(
        "evidence_request.assigned",
        "evidence_request",
        id.toString(),
        List.of(
            version.assessmentId().toString(),
            version.versionId().toString(),
            TenantContextHolder.require().userId().orElseThrow().toString()));
  }

  /** "requested" opens a request again; how far it is then follows from its accepted uploads. */
  private static String next(Request request, String wanted) {
    if (wanted.equals(request.status())) {
      return wanted;
    }
    return switch (wanted) {
      case "requested" -> request.acceptedUploads() > 0 ? "partially_collected" : "requested";
      case "blocked" -> {
        if ("collected".equals(request.status())) {
          throw refused("STATUS_NOT_ALLOWED", "Open the request again first");
        }
        yield wanted;
      }
      case "collected" -> {
        if (request.acceptedUploads() == 0) {
          throw refused("NOTHING_COLLECTED", "No file of this request has passed its checks yet");
        }
        yield wanted;
      }
      default -> throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    };
  }

  /** A request the caller may see: in scope and, for a contributor, their own. */
  private Request usable(UUID id) {
    TenantContext context = TenantContextHolder.require();
    Request request = store.find(id).orElseThrow(ApiException::notFound);
    EvidenceService.visible(versions.byId(request.versionId()).orElse(null));
    if (EvidenceService.onlyContributes(context)
        && !request.ownerUserId().equals(context.userId().orElse(null))) {
      throw ApiException.notFound();
    }
    return request;
  }

  /** An upload may name a request the caller sees, of the same version and its requirements. */
  void requireUsableFor(UUID id, VersionContext version, List<String> requirementIds) {
    Request request = usable(id);
    if (!request.versionId().equals(version.versionId())
        || !request.requirementIds().containsAll(requirementIds)) {
      throw refused(
          "REQUEST_MISMATCH", "The evidence request is for another assessment or requirement");
    }
    if ("collected".equals(request.status())) {
      throw ApiException.conflict("REQUEST_CLOSED", "This evidence request is closed");
    }
  }

  /** What can be uploaded, reduced to the requirements that expect evidence in this version. */
  private List<EvidenceDefinition> requestable(VersionContext version) {
    return catalogue.evidenceDefinitions(version.packVersionId()).stream()
        // Nobody is asked to upload what only counts if the product reads it itself.
        .filter(d -> d.accepts(null))
        .map(d ->
            d.withRequirements(
                d.requirementIds().stream()
                    .distinct()
                    .filter(r -> transitions.expectsEvidence(version.versionId(), r))
                    .toList()))
        .filter(d -> !d.requirementIds().isEmpty())
        .toList();
  }

  private static boolean mayOwn(Members.Member m, VersionContext version) {
    return m.canAccessProduct(version.productId())
        && m.roles().stream().anyMatch(MAY_OWN::contains);
  }

  /** Also for whom the plan names: the one who will be asked. */
  void requireOwner(UUID ownerUserId, VersionContext version) {
    members
        .activeMember(ownerUserId)
        .filter(m -> mayOwn(m, version))
        .orElseThrow(() ->
            refused("OWNER_NOT_ELIGIBLE", "This person may not upload evidence for this product"));
  }

  private static void requireDue(LocalDate due) {
    // It can still be yesterday where the person is.
    if (due.isBefore(LocalDate.now(ZoneOffset.UTC).minusDays(1))) {
      throw refused("DUE_DATE_PAST", "The due date is in the past");
    }
    if (due.isAfter(LocalDate.now(ZoneOffset.UTC).plusYears(5))) {
      throw refused("DUE_DATE_TOO_FAR", "The due date is more than five years away");
    }
  }

  private Map<String, EvidenceDefinition> byId(VersionContext version) {
    // A list stays readable when the pack fails its check; its titles are then missing.
    if (catalogue
        .pinned(version.packVersionId())
        .map(PackCatalogue.Pinned::integrityFailed)
        .orElse(true)) {
      return Map.of();
    }
    return catalogue.evidenceDefinitions(version.packVersionId()).stream()
        .collect(
            Collectors.toMap(EvidenceDefinition::definitionId, Function.identity(), (a, b) -> a));
  }

  private static RequestView view(
      Request r, Map<String, EvidenceDefinition> definitions, boolean versionClosed) {
    EvidenceDefinition definition = definitions.get(r.definitionId());
    UUID me = TenantContextHolder.require().userId().orElse(null);
    return new RequestView(
        r.id(),
        r.definitionId(),
        definition == null ? null : definition.title(),
        r.requirementIds(),
        r.ownerUserId(),
        r.ownerUserId().equals(me),
        r.dueDate(),
        r.status(),
        r.blockedReason(),
        r.acceptedUploads(),
        versionClosed,
        r.createdAt().toInstant().toString(),
        etag(r));
  }

  private static String etag(Request r) {
    return "\"er-" + r.rowVersion() + "\"";
  }

  private void record(String action, UUID id, Map<String, String> details) {
    audit.record(action, AuditOutcome.SUCCESS, "evidence_request", id.toString(), details);
  }

  private static ApiException refused(String code, String message) {
    return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
  }
}
