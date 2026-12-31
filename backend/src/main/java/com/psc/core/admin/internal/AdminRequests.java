package com.psc.core.admin.internal;

import com.psc.core.admin.internal.persistence.AdminRequestStore;
import com.psc.core.admin.internal.persistence.AdminRequestStore.Request;
import com.psc.core.assessors.AssessorQualifications;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.PlanAdministration;
import com.psc.core.identityaccess.OperatorStepUp;
import com.psc.core.packregistry.PackAdministration;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.OperatorContext;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.security.OperatorRole;
import com.psc.core.shared.web.ApiException;
import com.psc.core.tenancy.TenantProvisioning;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Two-person admin requests (ADR-0034 §5): one operator requests, a different operator holding the
 * kind's role approves with step-up, and the approval re-runs every check before acting. The
 * requester can never decide (service and database CHECK); requests expire after 24 hours.
 */
@Service
class AdminRequests {

  /** Request kinds and the operator role that may request and decide them. */
  enum Kind {
    PACK_INSTALL(OperatorRole.PACK_OPERATOR),
    PACK_WITHDRAW(OperatorRole.PACK_OPERATOR),
    TENANT_PROVISION(OperatorRole.TENANT_OPERATOR),
    IDP_DOMAINS_CHANGE(OperatorRole.TENANT_OPERATOR),
    ASSESSOR_QUALIFICATION(OperatorRole.TENANT_OPERATOR),
    PLAN_ASSIGNMENT(OperatorRole.TENANT_OPERATOR),
    OPERATOR_CREDENTIAL_RESET(OperatorRole.PLATFORM_ADMIN),
    /** Requested by the pending operator itself; decided by an active platform_admin (H1). */
    OPERATOR_ACTIVATION(OperatorRole.PLATFORM_ADMIN);

    final OperatorRole role;

    Kind(OperatorRole role) {
      this.role = role;
    }

    String code() {
      return name().toLowerCase(Locale.ROOT);
    }

    static Kind of(String code) {
      return Arrays.stream(values()).filter(k -> k.code().equals(code)).findFirst().orElseThrow();
    }
  }

  /** Request field holding the requester's identities (internal: not in the summary). */
  static final String REQUESTER_IDS = "requesterIdentities";

  /** Fields an operator types freely; checksums and names are checked by their own rules. */
  private static final List<String> FREE_TEXT =
      List.of("name", "qualification", "evidenceNote", "domainEvidence", "reason");

  private static final int MAX_QUALIFIED_YEARS = 3;

  private static final Pattern DOMAIN =
      Pattern.compile("^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");
  private static final Pattern EMAIL =
      Pattern.compile(
          "^[a-z0-9._%+-]{1,64}@([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");

  private final AdminRequestStore store;
  private final PackAdministration packs;
  private final TenantProvisioning tenants;
  private final AssessorQualifications assessors;
  private final PlanAdministration plans;
  private final OperatorStepUp operators;
  private final AuditLog audit;
  private final JsonMapper json;
  private final String workforceIssuer;

  AdminRequests(
      AdminRequestStore store,
      PackAdministration packs,
      TenantProvisioning tenants,
      AssessorQualifications assessors,
      PlanAdministration plans,
      OperatorStepUp operators,
      AuditLog audit,
      JsonMapper json,
      @Value("${spring.security.oauth2.client.provider.workforce.issuer-uri}")
          String workforceIssuer) {
    this.store = store;
    this.packs = packs;
    this.tenants = tenants;
    this.assessors = assessors;
    this.plans = plans;
    this.operators = operators;
    this.audit = audit;
    this.json = json;
    this.workforceIssuer = workforceIssuer;
  }

  /** Creates a request after its kind's checks; a replay with the same key returns it. */
  Map<String, Object> request(Kind kind, Map<String, Object> fields, UUID idemKey) {
    // Any pending operator may ask for its own activation; other kinds need the kind's role.
    OperatorContext op =
        kind == Kind.OPERATOR_ACTIVATION ? OperatorContextHolder.require() : requireRole(kind);
    fields.forEach(AdminRequests::requireClean);
    validate(kind, fields, op);
    Map<String, Object> payload = new LinkedHashMap<>(fields);
    payload.put(REQUESTER_IDS, new ArrayList<>(new TreeSet<>(op.identities())));
    String payloadJson = json.writeValueAsString(payload);
    String sha = sha256(json.writeValueAsString(fields));
    Request row =
        store.inTransaction(tx -> {
          Optional<Request> existing = tx.byIdempotencyKey(op.operatorId(), idemKey);
          if (existing.isPresent()) {
            if (!existing.get().payloadSha256().equals(sha)
                || !existing.get().kind().equals(kind.code())) {
              throw new ApiException(
                  HttpStatus.UNPROCESSABLE_CONTENT,
                  "IDEMPOTENCY_KEY_REUSED",
                  "Idempotency-Key was used with a different request");
            }
            return existing.get();
          }
          Request created = tx.insert(kind.code(), payloadJson, sha, op.operatorId(), idemKey);
          // In the same transaction as the request (review 1.3c M7).
          audit.recordAdmin(
              "adminRequest",
              AuditOutcome.SUCCESS,
              Map.of(
                  "operator", op.operatorId().toString(),
                  "kind", kind.code(),
                  "requestId", created.id().toString()));
          return created;
        });
    return view(row);
  }

  /** Approves (and performs) or rejects a pending request of another operator. */
  Map<String, Object> decide(
      UUID requestId, boolean approve, String rationale, Map<String, String> stepUpEvidence) {
    OperatorContext op = OperatorContextHolder.require();
    if (rationale != null) {
      requireClean(List.of(rationale));
    }
    String[] closed = {null};
    boolean completed = false;
    Request decided;
    try {
      decided = decideInTransaction(requestId, approve, rationale, stepUpEvidence, op, closed);
      completed = true;
    } finally {
      if (!completed) {
        // The decision rolled back (refused or failed): the attempt is still recorded, in its own
        // transaction (re-review 2, finding 4).
        audit.recordPlatform(
            "adminDecideRequest",
            AuditOutcome.FAILURE,
            Map.of(
                "operator", op.operatorId().toString(),
                "requestId", requestId.toString(),
                "reason", "not_completed"));
      }
    }
    if (closed[0] != null) {
      throw ApiException.conflict(closed[0], "The request is no longer pending");
    }
    return view(decided);
  }

  /** Takes a qualification away; recorded in the same transaction. */
  void withdrawQualification(UUID qualificationId, String reason) {
    OperatorContext op = OperatorContextHolder.require();
    requireClean(List.of(reason));
    store.inTransaction(tx -> {
      if (!assessors.withdraw(qualificationId, op.operatorId(), reason)) {
        throw ApiException.notFound();
      }
      audit.recordAdmin(
          "adminWithdrawAssessorVerification",
          AuditOutcome.SUCCESS,
          Map.of(
              "operator", op.operatorId().toString(),
              "qualificationId", qualificationId.toString()));
      return null;
    });
  }

  private static boolean hasEmail(Set<String> identities) {
    return identities.stream().anyMatch(i -> i.startsWith("email:"));
  }

  /** Every text of a request, however deep; identifiers and checksums may be in the others. */
  private static void requireClean(String field, Object value) {
    switch (value) {
      case Map<?, ?> many -> many.forEach((name, one) -> requireClean(name.toString(), one));
      case Collection<?> many -> many.forEach(one -> requireClean(field, one));
      case String text when !FREE_TEXT.contains(field) -> {
        if (DlpRuleset.packaged().prohibitedDetail(text)) {
          throw refused("PROHIBITED_CONTENT", "The text contains data that must not be stored");
        }
      }
      case String text -> requireClean(List.of(text));
      case null, default -> {}
    }
  }

  /** What operators type is stored for good, so card data and secrets are refused before. */
  private static void requireClean(Collection<?> values) {
    for (Object value : values) {
      if (value instanceof String text && DlpRuleset.packaged().prohibited(text)) {
        throw refused("PROHIBITED_CONTENT", "The text contains data that must not be stored");
      }
    }
  }

  private Request decideInTransaction(
      UUID requestId,
      boolean approve,
      String rationale,
      Map<String, String> stepUpEvidence,
      OperatorContext op,
      String[] closed) {
    return store.inTransaction(tx -> {
      Request r = tx.lock(requestId).orElseThrow(ApiException::notFound);
      Kind kind = Kind.of(r.kind());
      if (!"pending".equals(r.status())) {
        closed[0] = "REQUEST_CLOSED";
        return r;
      }
      if (r.expired()) {
        tx.expire(r.id());
        closed[0] = "REQUEST_EXPIRED";
        return r;
      }
      if (r.requestedBy().equals(op.operatorId())) {
        throw sod("The requester cannot decide their own request");
      }
      // The decider's role, status and key are re-read inside this transaction (re-review
      // N-L3): a reset or deactivation that committed meanwhile stops the decision.
      if (!op.roles().contains(kind.role) || !operators.mayAct(op.operatorId(), kind.role.code())) {
        throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
      }
      JsonNode payload = json.readTree(r.payload());
      if (kind == Kind.OPERATOR_CREDENTIAL_RESET
          && op.operatorId().toString().equals(payload.path("operatorId").asString())) {
        throw sod("An operator cannot approve the reset of their own keys");
      }
      List<Set<String>> actors = actors(payload, op);
      boolean twoPeople = Set.of(Kind.ASSESSOR_QUALIFICATION, Kind.PLAN_ASSIGNMENT).contains(kind);
      if (twoPeople && !actors.stream().allMatch(AdminRequests::hasEmail)) {
        // Without a verified address nobody can tell whether these are two people.
        throw ApiException.forbidden(
            "SOD_UNVERIFIABLE", "Both operators need a verified email address for this");
      }
      if (twoPeople && !Collections.disjoint(actors.get(0), actors.get(1))) {
        throw sod("Two different people decide this, not two accounts of one person");
      }
      if (!approve) {
        tx.decide(r.id(), "rejected", op.operatorId(), rationale, null);
        return audited(tx.lock(r.id()).orElseThrow(), op, stepUpEvidence);
      }
      String status = "approved";
      Map<String, Object> result;
      try {
        result = perform(kind, payload, op, requestId, r.requestedBy(), rationale);
      } catch (PackAdministration.Refused e) {
        status = "failed";
        result = Map.of("code", e.code());
      }
      // Provisioning and gated pack functions close their request themselves (re-review N-M2;
      // ADR-0034 amendment 2).
      if ("pending".equals(tx.lock(r.id()).orElseThrow().status())) {
        tx.decide(r.id(), status, op.operatorId(), rationale, json.writeValueAsString(result));
      }
      return audited(tx.lock(r.id()).orElseThrow(), op, stepUpEvidence);
    });
  }

  /** Audits a decision inside the deciding transaction (review 1.3c M7). */
  private Request audited(Request decided, OperatorContext op, Map<String, String> stepUpEvidence) {
    Map<String, String> details = new HashMap<>(stepUpEvidence);
    details.put("operator", op.operatorId().toString());
    details.put("requestId", decided.id().toString());
    details.put("kind", decided.kind());
    details.put("status", decided.status());
    audit.recordAdmin(
        "adminDecideRequest",
        "failed".equals(decided.status()) ? AuditOutcome.FAILURE : AuditOutcome.SUCCESS,
        details);
    return decided;
  }

  /** Pending requests the caller may decide, and the caller's own requests. */
  List<Map<String, Object>> list(int limit) {
    OperatorContext op = OperatorContextHolder.require();
    List<String> kinds =
        Arrays.stream(Kind.values())
            .filter(k -> op.roles().contains(k.role))
            .map(Kind::code)
            .toList();
    return store.inTransaction(tx -> tx.visible(op.operatorId(), kinds, limit)).stream()
        .map(this::view)
        .toList();
  }

  private Map<String, Object> perform(
      Kind kind,
      JsonNode p,
      OperatorContext op,
      UUID requestId,
      UUID requestedBy,
      String rationale) {
    // The requester must still be able to act with the kind's role (H1, re-review N-M1).
    if (kind != Kind.OPERATOR_ACTIVATION && !operators.mayAct(requestedBy, kind.role.code())) {
      throw new PackAdministration.Refused(
          "REQUESTER_NOT_ACTIVE", "the requesting operator is no longer active");
    }
    List<Set<String>> actors = actors(p, op);
    return switch (kind) {
      case PACK_INSTALL -> {
        UUID versionId =
            packs.install(
                p.path("packId").asString(),
                p.path("packVersion").asString(),
                p.path("bundleSha256").asString(),
                actors,
                requestedBy + "," + op.operatorId(),
                requestId,
                op.operatorId(),
                rationale);
        yield Map.of("packVersionId", versionId.toString());
      }
      case PACK_WITHDRAW -> {
        packs.withdraw(
            p.path("packId").asString(),
            p.path("packVersion").asString(),
            actors,
            requestId,
            op.operatorId(),
            rationale);
        yield Map.of("withdrawn", true);
      }
      case TENANT_PROVISION -> {
        // Checked again at approval: the IdP may have been created meanwhile.
        if (tenants.idpExists(
            p.path("idp").path("issuer").asString(), p.path("idp").path("idpKey").asString())) {
          throw new PackAdministration.Refused("IDP_EXISTS", "the identity provider exists");
        }
        if (isWorkforceIssuer(p.path("idp").path("issuer").asString())) {
          throw new PackAdministration.Refused(
              "WORKFORCE_ISSUER_NOT_ALLOWED", "the workforce IdP cannot be a tenant IdP");
        }
        if (!tenants.domainsInUse(strings(p.path("verifiedDomains")), null, null).isEmpty()) {
          throw new PackAdministration.Refused(
              "DOMAIN_IN_USE", "a domain is verified for another IdP");
        }
        UUID tenantId = tenants.provision(requestId, op.operatorId(), rationale);
        yield Map.of("tenantId", tenantId.toString(), "cellsKeysQuotas", "not_yet_available");
      }
      case IDP_DOMAINS_CHANGE -> {
        UUID tenantId = UUID.fromString(p.path("tenantId").asString());
        String idpKey = p.path("idpKey").asString();
        List<String> domains = strings(p.path("verifiedDomains"));
        if (!tenants.domainsInUse(domains, tenantId, idpKey).isEmpty()) {
          throw new PackAdministration.Refused(
              "DOMAIN_IN_USE", "a domain is verified for another IdP");
        }
        if (!tenants.changeDomains(requestId, op.operatorId(), rationale)) {
          throw new PackAdministration.Refused("NOT_FOUND", "the identity provider is gone");
        }
        yield Map.of("changed", true);
      }
      case ASSESSOR_QUALIFICATION -> {
        UUID user = UUID.fromString(p.path("userId").asString());
        if (assessors
                .refusal(
                    user,
                    p.path("packId").asString(),
                    p.path("sample").asBoolean(),
                    List.of(requestedBy, op.operatorId()))
                .isPresent()
            || LocalDate.parse(p.path("verifiedUntil").asString())
                .isBefore(LocalDate.now(ZoneOffset.UTC))) {
          throw new PackAdministration.Refused(
              "QUALIFICATION_STALE", "the person, the standard or the end date no longer fits");
        }
        UUID id = assessors.record(requestId, op.operatorId(), rationale);
        yield Map.of("qualificationId", id.toString());
      }
      case PLAN_ASSIGNMENT -> {
        String reason =
            plans.refusal(
                UUID.fromString(p.path("tenantId").asString()),
                p.path("planId").asString(),
                p.path("planVersion").asInt(),
                p.path("trial").asBoolean(),
                p.hasNonNull("endsOn") ? LocalDate.parse(p.path("endsOn").asString()) : null);
        if (reason != null) {
          throw new PackAdministration.Refused(reason, "the plan cannot be assigned");
        }
        UUID id = plans.assign(requestId, op.operatorId(), rationale);
        yield Map.of("subscriptionId", id.toString());
      }
      case OPERATOR_CREDENTIAL_RESET -> {
        int revoked = operators.resetCredentials(UUID.fromString(p.path("operatorId").asString()));
        yield Map.of("revokedCredentials", revoked);
      }
      case OPERATOR_ACTIVATION -> {
        List<UUID> keys = new ArrayList<>();
        p.path("credentialIds").forEach(n -> keys.add(UUID.fromString(n.asString())));
        // Only while the operator's status generation and keys are those the request named.
        if (!operators.activate(
            requestedBy, strings(p.path("roles")), keys, p.path("generation").asLong(-1))) {
          throw new PackAdministration.Refused(
              "ACTIVATION_STALE", "the operator's keys or status changed since the request");
        }
        yield Map.of("activated", true, "roles", strings(p.path("roles")));
      }
    };
  }

  /** Request-time checks per kind; the approval repeats the ones that can change meanwhile. */
  private void validate(Kind kind, Map<String, Object> f, OperatorContext op) {
    switch (kind) {
      case PACK_INSTALL -> {
        try {
          packs.checkInstall(
              (String) f.get("packId"),
              (String) f.get("packVersion"),
              (String) f.get("bundleSha256"),
              List.of(Set.copyOf(op.identities())),
              op.operatorId().toString());
        } catch (PackAdministration.Refused e) {
          throw refused(e.code(), "The pack cannot be installed: " + e.code());
        }
      }
      case PACK_WITHDRAW -> {
        if (!packs.withdrawable((String) f.get("packId"), (String) f.get("packVersion"))) {
          throw refused("NOT_WITHDRAWABLE", "Only a version under advisory can be withdrawn");
        }
        try {
          packs.checkWithdrawal(
              (String) f.get("packId"),
              (String) f.get("packVersion"),
              List.of(Set.copyOf(op.identities())));
        } catch (PackAdministration.Refused e) {
          throw refused(e.code(), "The pack cannot be withdrawn: " + e.code());
        }
      }
      case TENANT_PROVISION -> {
        @SuppressWarnings("unchecked")
        Map<String, Object> idp = (Map<String, Object>) f.get("idp");
        String issuer = (String) idp.get("issuer");
        if (!validIssuer(issuer)) {
          throw refused("INVALID_ISSUER", "The issuer must be an absolute https URL");
        }
        if (isWorkforceIssuer(issuer)) {
          throw refused("WORKFORCE_ISSUER_NOT_ALLOWED", "The workforce IdP cannot be a tenant IdP");
        }
        if (tenants.idpExists(issuer, (String) idp.get("idpKey"))) {
          throw ApiException.conflict("IDP_EXISTS", "The identity provider is already in use");
        }
        domains(f.get("verifiedDomains"));
        @SuppressWarnings("unchecked")
        List<String> verified = (List<String>) f.get("verifiedDomains");
        inUse(tenants.domainsInUse(verified, null, null));
        String email = ((String) f.get("firstAdminEmail")).toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(email).matches()) {
          throw refused("INVALID_EMAIL", "The first administrator email is not valid");
        }
        // The first administrator belongs to one of the verified domains (review 1.3c L9).
        if (!verified.contains(email.substring(email.indexOf('@') + 1))) {
          throw refused(
              "FIRST_ADMIN_DOMAIN", "The first administrator email must use a verified domain");
        }
        f.put("firstAdminEmail", email);
      }
      case IDP_DOMAINS_CHANGE -> {
        if (!tenants.tenantHasIdp(
            UUID.fromString((String) f.get("tenantId")), (String) f.get("idpKey"))) {
          throw ApiException.notFound();
        }
        domains(f.get("verifiedDomains"));
        @SuppressWarnings("unchecked")
        List<String> verified = (List<String>) f.get("verifiedDomains");
        inUse(
            tenants.domainsInUse(
                verified, UUID.fromString((String) f.get("tenantId")), (String) f.get("idpKey")));
      }
      case ASSESSOR_QUALIFICATION -> {
        LocalDate until = LocalDate.parse((String) f.get("verifiedUntil"));
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (until.isBefore(today) || until.isAfter(today.plusYears(MAX_QUALIFIED_YEARS))) {
          throw refused(
              "INVALID_END",
              "A qualification is recorded for at most " + MAX_QUALIFIED_YEARS + " years");
        }
        Optional<String> reason =
            assessors.refusal(
                UUID.fromString((String) f.get("userId")),
                (String) f.get("packId"),
                (Boolean) f.get("sample"),
                List.of(op.operatorId()));
        if (reason.isPresent()) {
          throw refused(reason.get(), "The qualification cannot be recorded: " + reason.get());
        }
        if (!assessors.mayBePrinted((String) f.get("qualification"))) {
          throw refused("RESTRICTED_WORDING", "The qualification uses words a report must not");
        }
      }
      case PLAN_ASSIGNMENT -> {
        String ends = (String) f.get("endsOn");
        String reason =
            plans.refusal(
                UUID.fromString((String) f.get("tenantId")),
                (String) f.get("planId"),
                (Integer) f.get("planVersion"),
                (Boolean) f.get("trial"),
                ends == null ? null : LocalDate.parse(ends));
        if (reason != null) {
          throw refused(reason, "The plan cannot be assigned: " + reason);
        }
      }
      case OPERATOR_CREDENTIAL_RESET -> {
        UUID target = UUID.fromString((String) f.get("operatorId"));
        if (!operators.exists(target)) {
          throw ApiException.notFound();
        }
        if (target.equals(op.operatorId())) {
          throw sod("An operator cannot request the reset of their own keys");
        }
      }
      case OPERATOR_ACTIVATION -> {
        if (!op.operatorId().toString().equals(f.get("operatorId"))) {
          throw sod("An operator can only request its own activation");
        }
        // Pending operators ask for activation; active ones for IdP roles not yet approved.
        List<String> idpRoles = op.idpRoles().stream().map(OperatorRole::code).sorted().toList();
        boolean pending = operators.status(op.operatorId()).filter("pending"::equals).isPresent();
        if (!pending && operators.approvedRoles(op.operatorId()).containsAll(idpRoles)) {
          throw refused("NOTHING_TO_ACTIVATE", "The operator is active with all its IdP roles");
        }
        OperatorStepUp.Activation basis =
            operators.activationBasis(op.operatorId()).orElseThrow(ApiException::notFound);
        f.put("roles", idpRoles);
        f.put("credentialIds", basis.credentialIds().stream().map(UUID::toString).toList());
        f.put("generation", basis.generation());
      }
      default -> throw new IllegalStateException("unhandled request kind " + kind);
    }
  }

  private static void inUse(List<String> taken) {
    if (!taken.isEmpty()) {
      throw refused(
          "DOMAIN_IN_USE",
          "Already verified for another identity provider: " + String.join(", ", taken));
    }
  }

  /** Issuers are compared in one normal form (review 1.3c L4, re-review I-a). */
  private boolean isWorkforceIssuer(String issuer) {
    return com.psc.core.shared.security.Issuers.same(workforceIssuer, issuer);
  }

  /** An absolute https URL without query or fragment (http only for loopback development IdPs). */
  static boolean validIssuer(String issuer) {
    try {
      java.net.URI uri = new java.net.URI(issuer);
      if (uri.getHost() == null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null
          || uri.getRawUserInfo() != null) {
        return false;
      }
      return "https".equals(uri.getScheme())
          || ("http".equals(uri.getScheme())
              && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost())));
    } catch (java.net.URISyntaxException e) {
      return false;
    }
  }

  private static void domains(Object value) {
    List<?> list = (List<?>) value;
    if (list.isEmpty() || list.size() > 20) {
      throw refused("INVALID_DOMAINS", "Between 1 and 20 verified domains are required");
    }
    TreeSet<String> seen = new TreeSet<>();
    for (Object d : list) {
      String domain = String.valueOf(d);
      if (!DOMAIN.matcher(domain).matches() || !seen.add(domain)) {
        throw refused("INVALID_DOMAINS", "Verified domains must be distinct lower-case names");
      }
    }
  }

  private OperatorContext requireRole(Kind kind) {
    OperatorContext op = OperatorContextHolder.require();
    if (!op.roles().contains(kind.role)) {
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    return op;
  }

  /**
   * The requester's and the approver's identities, one set per operator: pack SoD checks each
   * operator on its own (review 1.3c M5).
   */
  private static List<Set<String>> actors(JsonNode payload, OperatorContext op) {
    Set<String> requester = new java.util.HashSet<>();
    payload.path(REQUESTER_IDS).forEach(n -> requester.add(n.asString()));
    return List.of(Set.copyOf(requester), Set.copyOf(op.identities()));
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.asString()));
    return out;
  }

  private Map<String, Object> view(Request r) {
    Map<String, Object> v = new LinkedHashMap<>();
    v.put("requestId", r.id().toString());
    v.put("kind", r.kind());
    v.put("status", r.expired() && "pending".equals(r.status()) ? "expired" : r.status());
    JsonNode summary = json.readTree(r.payload());
    if (summary instanceof tools.jackson.databind.node.ObjectNode object) {
      object.remove(REQUESTER_IDS);
    }
    v.put("summary", summary);
    v.put("requestedBy", r.requestedBy().toString());
    v.put("requestedAt", r.createdAt().toInstant().toString());
    v.put("expiresAt", r.expiresAt().toInstant().toString());
    v.put("decidedBy", r.decidedBy() == null ? null : r.decidedBy().toString());
    v.put("decidedAt", r.decidedAt() == null ? null : r.decidedAt().toInstant().toString());
    v.put("result", r.result() == null ? null : json.readTree(r.result()));
    return v;
  }

  private static ApiException sod(String message) {
    return ApiException.forbidden("SOD_VIOLATION", message);
  }

  static ApiException refused(String code, String message) {
    return ApiException.rejected(message, List.of(Map.of("code", code, "message", message)));
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
