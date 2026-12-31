package com.psc.core.connections.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quotas;
import com.psc.core.connections.internal.persistence.ConnectionStore;
import com.psc.core.connections.internal.persistence.ConnectionStore.Connection;
import com.psc.core.connections.internal.persistence.ConnectionStore.Job;
import com.psc.core.connections.internal.persistence.ConnectionStore.Plan;
import com.psc.core.evidence.CollectedEvidence;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.EnvelopeEncryptor;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import com.psc.core.tenancy.ProductDirectory;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** What people do with connections. Outside the caller's products everything is 404. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ConnectionService {

  static final int JOBS_PER_HOUR = 10;

  /** A connection without its secret, which nobody ever gets back. */
  record ConnectionView(
      UUID connectionId,
      UUID productId,
      UUID environmentId,
      String name,
      String provider,
      String baseUrl,
      String resource,
      boolean practice,
      String status,
      boolean paused,
      String lastError,
      String verifiedAt,
      boolean createdByMe,
      String createdAt) {}

  record PlanView(
      UUID planId,
      UUID assessmentId,
      String capability,
      List<String> requirementIds,
      String schedule,
      String nextDueAt,
      UUID evidenceId,
      String lastSuccessAt) {

    PlanView {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  record JobView(
      UUID jobId,
      UUID planId,
      String capability,
      boolean scheduled,
      String status,
      String error,
      Integer notRead,
      boolean unchanged,
      String createdAt,
      String finishedAt) {}

  private final ConnectionStore store;
  private final Catalogue catalogue;
  private final ProductDirectory products;
  private final CollectedEvidence evidence;
  private final EnvelopeEncryptor encryptor;
  private final Quotas quotas;
  private final AuditLog audit;
  private final boolean enabled;

  ConnectionService(
      ConnectionStore store,
      Catalogue catalogue,
      ProductDirectory products,
      CollectedEvidence evidence,
      EnvelopeEncryptor encryptor,
      Quotas quotas,
      AuditLog audit,
      @Value("${psc.collection.enabled:true}") boolean enabled) {
    this.store = store;
    this.catalogue = catalogue;
    this.products = products;
    this.evidence = evidence;
    this.encryptor = encryptor;
    this.quotas = quotas;
    this.audit = audit;
    this.enabled = enabled;
  }

  static String purpose(UUID connectionId) {
    return "connection:" + connectionId;
  }

  List<ConnectionView> list(UUID productId) {
    TenantContext context = TenantContextHolder.require();
    return store.connections().stream()
        .filter(c -> context.canAccessProduct(c.productId()))
        .filter(c -> productId == null || productId.equals(c.productId()))
        .map(c -> view(c, me()))
        .toList();
  }

  ConnectionView create(
      UUID environmentId,
      String name,
      String provider,
      String baseUrl,
      String resource,
      String credential) {
    UUID product =
        products
            .productOfEnvironment(environmentId)
            .filter(TenantContextHolder.require()::canAccessProduct)
            .orElseThrow(ApiException::notFound);
    quotas.requireActivePlan();
    Catalogue.Address address = catalogue.address(provider, baseUrl);
    Catalogue.checkResource(provider, resource);
    if (Catalogue.JENKINS.equals(provider) && credential.indexOf(':') < 1) {
      throw Catalogue.invalid("For Jenkins enter user name, colon and API token");
    }
    // Both become part of the evidence for good, so nothing prohibited may be in them.
    if (DlpRuleset.packaged().prohibited(address.baseUrl())
        || DlpRuleset.packaged().prohibited(resource)) {
      throw Catalogue.invalid("The address or name holds a number or key that must not be stored");
    }
    UUID id = UUID.randomUUID();
    store.insert(
        new Connection(
            id,
            product,
            environmentId,
            DlpRuleset.packaged().storable(name),
            provider,
            address.baseUrl(),
            resource,
            address.practice(),
            null,
            false,
            null,
            null,
            me(),
            null),
        encryptor.encrypt(credential.getBytes(StandardCharsets.UTF_8), purpose(id)));
    audit.record(
        "createConnection",
        AuditOutcome.SUCCESS,
        "connection",
        id.toString(),
        Map.of(
            "provider", provider,
            "environmentId", environmentId.toString(),
            "practice", String.valueOf(address.practice())));
    return view(store.connection(id).orElseThrow(), me());
  }

  void delete(UUID connectionId) {
    visible(connectionId);
    store.revoke(connectionId);
    record("deleteConnection", connectionId, Map.of());
  }

  ConnectionView setPaused(UUID connectionId, boolean paused) {
    visible(connectionId);
    store.setPaused(connectionId, paused);
    record("setConnectionPaused", connectionId, Map.of("paused", String.valueOf(paused)));
    return view(visible(connectionId), me());
  }

  /** Asks the collector to try the connection. */
  Map<String, Object> verify(UUID connectionId) {
    visible(connectionId);
    return start("verifyConnection", connectionId, null);
  }

  List<PlanView> plans(UUID connectionId) {
    visible(connectionId);
    TenantContext context = TenantContextHolder.require();
    return store.plans(connectionId).stream()
        .filter(p ->
            evidence
                .target(p.assessmentId())
                .filter(t -> context.canAccessProduct(t.productId()))
                .isPresent())
        .map(ConnectionService::view)
        .toList();
  }

  PlanView savePlan(
      UUID connectionId,
      UUID assessmentId,
      String capability,
      List<String> requirementIds,
      String schedule) {
    Connection connection = visible(connectionId);
    if (catalogue.capability(connection.provider(), capability).isEmpty()) {
      throw Catalogue.invalid("This cannot be read from the connected system");
    }
    CollectedEvidence.Target target =
        evidence
            .target(assessmentId)
            .filter(t -> TenantContextHolder.require().canAccessProduct(t.productId()))
            .orElseThrow(ApiException::notFound);
    if (target.closed()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    List<String> requirements = List.copyOf(new LinkedHashSet<>(requirementIds));
    List<Map<String, String>> unknown =
        evidence.notAssessed(assessmentId, requirements).stream()
            .sorted()
            .map(id ->
                Map.of(
                    "code",
                    "UNKNOWN_REQUIREMENT",
                    "message",
                    "Requirement "
                        + DlpRuleset.packaged().storable(id)
                        + " is not assessed in this assessment version"))
            .toList();
    if (!unknown.isEmpty()) {
      throw ApiException.rejected("Unknown requirements", unknown);
    }
    List<Map<String, String>> refused =
        evidence.notAccepted(assessmentId, requirements, connection.provider()).stream()
            .sorted()
            .map(id ->
                Map.of(
                    "code",
                    "SOURCE_NOT_ACCEPTED",
                    "message",
                    "The compliance pack accepts no evidence from this system for " + id))
            .toList();
    if (!refused.isEmpty()) {
      throw ApiException.rejected("Source not accepted", refused);
    }
    UUID plan =
        store.savePlan(connectionId, assessmentId, capability, requirements, schedule, me());
    record(
        "saveCollectionPlan",
        connectionId,
        Map.of(
            "planId", plan.toString(),
            "assessmentId", assessmentId.toString(),
            "capability", capability,
            "schedule", schedule,
            "requirements", String.join(",", requirements)));
    return view(store.plan(plan).orElseThrow());
  }

  void endPlan(UUID connectionId, UUID planId) {
    plan(connectionId, planId);
    store.endPlan(planId);
    record("deleteCollectionPlan", connectionId, Map.of("planId", planId.toString()));
  }

  Map<String, Object> collect(UUID connectionId, UUID planId) {
    Plan plan = plan(connectionId, planId);
    if (evidence.target(plan.assessmentId()).orElseThrow(ApiException::notFound).closed()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    Connection connection = visible(connectionId);
    if (!"verified".equals(connection.status()) || connection.paused()) {
      throw ApiException.conflict(
          "CONNECTION_NOT_READY", "Check the connection first, or let it go on if it is paused");
    }
    return start("startCollection", connectionId, planId);
  }

  Page<JobView> jobs(UUID connectionId, Integer limit, String cursor) {
    visible(connectionId);
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    List<Job> rows =
        store.jobs(
            connectionId,
            before == null ? null : before.time(),
            before == null ? null : before.id(),
            size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      next = Cursors.encode(rows.get(size - 1).createdAt(), rows.get(size - 1).id());
    }
    return new Page<>(
        rows.stream()
            .map(j ->
                new JobView(
                    j.id(),
                    j.planId(),
                    j.capability(),
                    j.scheduled(),
                    j.status(),
                    j.error(),
                    j.notRead(),
                    j.unchanged(),
                    text(j.createdAt()),
                    text(j.finishedAt())))
            .toList(),
        next);
  }

  private Map<String, Object> start(String action, UUID connectionId, UUID planId) {
    if (!enabled) {
      throw ApiException.conflict("COLLECTION_OFF", "Collecting is switched off");
    }
    if (store.startedLastHour(connectionId) >= JOBS_PER_HOUR) {
      throw new ApiException(
              HttpStatus.TOO_MANY_REQUESTS,
              "TOO_MANY_COLLECTIONS",
              "This connection was used too often in the last hour. Try again later")
          .withProperty("retryAfterSeconds", 3600L);
    }
    UUID job =
        store
            .queue(connectionId, planId, me())
            .orElseThrow(() ->
                ApiException.conflict(
                    "COLLECTION_RUNNING", "This connection is being used; wait until it is done"));
    record(
        action,
        connectionId,
        planId == null
            ? Map.of("jobId", job.toString())
            : Map.of("jobId", job.toString(), "planId", planId.toString()));
    return Map.of("jobId", job.toString(), "status", "queued");
  }

  private Plan plan(UUID connectionId, UUID planId) {
    visible(connectionId);
    Plan plan =
        store
            .plan(planId)
            .filter(p -> p.active() && p.connectionId().equals(connectionId))
            .orElseThrow(ApiException::notFound);
    evidence
        .target(plan.assessmentId())
        .filter(t -> TenantContextHolder.require().canAccessProduct(t.productId()))
        .orElseThrow(ApiException::notFound);
    return plan;
  }

  private Connection visible(UUID connectionId) {
    return store
        .connection(connectionId)
        .filter(c -> !"revoked".equals(c.status()))
        .filter(c -> TenantContextHolder.require().canAccessProduct(c.productId()))
        .orElseThrow(ApiException::notFound);
  }

  private void record(String action, UUID connectionId, Map<String, String> details) {
    audit.record(action, AuditOutcome.SUCCESS, "connection", connectionId.toString(), details);
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static ConnectionView view(Connection c, UUID me) {
    return new ConnectionView(
        c.id(),
        c.productId(),
        c.environmentId(),
        c.name(),
        c.provider(),
        c.baseUrl(),
        c.resource(),
        c.practice(),
        c.status(),
        c.paused(),
        c.lastError(),
        text(c.verifiedAt()),
        c.createdBy().equals(me),
        text(c.createdAt()));
  }

  private static PlanView view(Plan p) {
    return new PlanView(
        p.id(),
        p.assessmentId(),
        p.capability(),
        p.requirementIds(),
        p.schedule(),
        text(p.nextDueAt()),
        p.evidenceId(),
        text(p.lastSuccessAt()));
  }

  private static String text(OffsetDateTime time) {
    return time == null ? null : time.toInstant().toString();
  }
}
