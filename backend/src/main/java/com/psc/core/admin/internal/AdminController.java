package com.psc.core.admin.internal;

import com.psc.core.admin.internal.AdminRequests.Kind;
import com.psc.core.assessors.AssessorQualifications;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.PlanAdministration;
import com.psc.core.identityaccess.OperatorStepUp;
import com.psc.core.packregistry.PackAdministration;
import com.psc.core.shared.persistence.AdminIdempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.OperatorContext;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.StoredText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Admin listener operations (ADR-0034 §5). Every write is verified with the operator's step-up
 * against the exact request; two-person kinds create requests, the rest act immediately.
 */
@RestController
@RequestMapping("/api/v1/admin")
class AdminController {

  private static final String PACK_ID = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$";
  private static final String VERSION = "^[0-9]+\\.[0-9]+\\.[0-9]+$";

  record PackInstall(
      @NotNull @Pattern(regexp = PACK_ID) String packId,
      @NotNull @Pattern(regexp = VERSION) String packVersion,
      @NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String bundleSha256) {}

  record Reason(@NotBlank @Size(max = 2000) String reason) {}

  record ResetReason(@NotBlank @Size(min = 10, max = 2000) String reason) {}

  record Advisory(
      @NotNull @Pattern(regexp = "low|medium|high|critical") String severity,
      @NotBlank @Size(max = 4000) String description,
      @Size(max = 500) List<@NotBlank @Size(max = 128) String> affectedRequirementIds) {}

  record Entitlement(@NotNull UUID tenantId) {}

  record Idp(
      @NotBlank @Size(max = 500) String issuer,
      @NotNull @Pattern(regexp = "^[A-Za-z0-9._-]{1,64}$") String idpKey) {}

  record Provision(
      @NotBlank @Size(max = 200) String name,
      @NotNull @Pattern(regexp = "^[a-z]{2,8}$") String geography,
      @NotNull @Valid Idp idp,
      @NotNull @Size(max = 20) List<@NotBlank @Size(max = 253) String> verifiedDomains,
      @NotBlank @Size(min = 10, max = 2000) String domainEvidence,
      @NotBlank @Size(max = 320) String firstAdminEmail) {}

  record DomainsChange(
      @NotNull @Pattern(regexp = "^[A-Za-z0-9._-]{1,64}$") String idpKey,
      @NotNull @Size(max = 20) List<@NotBlank @Size(max = 253) String> verifiedDomains,
      @NotBlank @Size(min = 10, max = 2000) String domainEvidence) {}

  record Qualification(
      @NotNull UUID userId,
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$") String packId,
      @NotBlank @Size(max = 100) String qualification,
      @NotNull Boolean sample,
      @NotNull LocalDate verifiedUntil,
      @NotBlank @Size(min = 10, max = 2000) String evidenceNote) {}

  record Withdrawal(@NotBlank @Size(min = 10, max = 2000) String reason) {}

  record PlanAssignment(
      @NotNull @Pattern(regexp = "^[a-z][a-z0-9-]{1,31}$") String planId,
      @NotNull @Min(1) @Max(10000) Integer planVersion,
      @NotNull Boolean trial,
      LocalDate endsOn) {}

  record Qualifications(List<AssessorQualifications.Recorded> items) {

    Qualifications {
      items = List.copyOf(items);
    }
  }

  record Plans(List<PlanAdministration.Plan> items) {

    Plans {
      items = List.copyOf(items);
    }
  }

  record Decision(
      @NotNull @Pattern(regexp = "approve|reject") String decision,
      @Size(max = 2000) String rationale) {}

  private final AdminRequests requests;
  private final PackAdministration packs;
  private final AssessorQualifications assessors;
  private final PlanAdministration plans;
  private final OperatorStepUp stepUp;
  private final AdminIdempotency idempotency;
  private final Bodies bodies;
  private final AuditLog audit;

  AdminController(
      AdminRequests requests,
      PackAdministration packs,
      AssessorQualifications assessors,
      PlanAdministration plans,
      OperatorStepUp stepUp,
      AdminIdempotency idempotency,
      Bodies bodies,
      AuditLog audit) {
    this.requests = requests;
    this.packs = packs;
    this.assessors = assessors;
    this.plans = plans;
    this.stepUp = stepUp;
    this.idempotency = idempotency;
    this.bodies = bodies;
    this.audit = audit;
  }

  @GetMapping("/requests")
  @Authz("adminListRequests")
  public Map<String, Object> adminListRequests(@RequestParam(required = false) Integer limit) {
    Map<String, Object> page = new LinkedHashMap<>();
    page.put("items", requests.list(Cursors.limit(limit)));
    page.put("nextCursor", null);
    return page;
  }

  @PostMapping("/requests/{requestId}/decision")
  @Authz("adminDecideRequest")
  public ResponseEntity<Object> adminDecideRequest(
      @PathVariable UUID requestId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Decision body = bodies.bind(raw, Decision.class);
    StoredText.require(body.rationale()); // before a checksum of it is kept
    return idempotency.execute(
        operator(),
        "adminDecideRequest:" + requestId,
        key,
        raw,
        HttpStatus.OK,
        () ->
            stepUp.verify(
                "adminDecideRequest", "admin_request", requestId.toString(), raw, assertion),
        evidence ->
            requests.decide(
                requestId, "approve".equals(body.decision()), body.rationale(), evidence));
  }

  @PostMapping("/packs/install-requests")
  @Authz("adminRequestPackInstall")
  public ResponseEntity<Object> adminRequestPackInstall(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    PackInstall body = bodies.bind(raw, PackInstall.class);
    stepUp.verify("adminRequestPackInstall", "admin_request", "new", raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("packId", body.packId());
    fields.put("packVersion", body.packVersion());
    fields.put("bundleSha256", body.bundleSha256());
    return accepted(requests.request(Kind.PACK_INSTALL, fields, key));
  }

  @PostMapping("/packs/{packId}/versions/{packVersion}/withdraw-requests")
  @Authz("adminRequestPackWithdrawal")
  public ResponseEntity<Object> adminRequestPackWithdrawal(
      @PathVariable String packId,
      @PathVariable String packVersion,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Reason body = bodies.bind(raw, Reason.class);
    requirePackRef(packId, packVersion);
    stepUp.verify(
        "adminRequestPackWithdrawal", "pack_version", packId + "@" + packVersion, raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("packId", packId);
    fields.put("packVersion", packVersion);
    fields.put("reason", body.reason());
    return accepted(requests.request(Kind.PACK_WITHDRAW, fields, key));
  }

  @PostMapping("/packs/{packId}/versions/{packVersion}/advisories")
  @Authz("adminRaisePackAdvisory")
  public ResponseEntity<Object> adminRaisePackAdvisory(
      @PathVariable String packId,
      @PathVariable String packVersion,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Advisory body = bodies.bind(raw, Advisory.class);
    StoredText.require(body.description());
    if (body.affectedRequirementIds() != null) {
      body.affectedRequirementIds().forEach(StoredText::require);
    }
    requirePackRef(packId, packVersion);
    return failureAudited(() ->
        idempotency.execute(
            operator(),
            "adminRaisePackAdvisory:" + packId + "@" + packVersion,
            key,
            raw,
            HttpStatus.CREATED,
            () ->
                stepUp.verify(
                    "adminRaisePackAdvisory",
                    "pack_version",
                    packId + "@" + packVersion,
                    raw,
                    assertion),
            evidence -> {
              refusing(() ->
                  packs.raiseAdvisory(
                      packId,
                      packVersion,
                      body.severity(),
                      body.description(),
                      body.affectedRequirementIds() == null
                          ? List.of()
                          : body.affectedRequirementIds(),
                      operator(),
                      actor()));
              return Map.of("raised", true);
            }));
  }

  @PostMapping("/packs/{packId}/entitlements")
  @Authz("adminEntitlePack")
  public ResponseEntity<Object> adminEntitlePack(
      @PathVariable String packId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Entitlement body = bodies.bind(raw, Entitlement.class);
    requirePackRef(packId, "0.0.0");
    return failureAudited(() ->
        idempotency.execute(
            operator(),
            "adminEntitlePack:" + packId,
            key,
            raw,
            HttpStatus.CREATED,
            () -> stepUp.verify("adminEntitlePack", "pack", packId, raw, assertion),
            evidence -> {
              refusing(() -> packs.entitle(body.tenantId(), packId, operator(), actor()));
              return Map.of("entitled", true);
            }));
  }

  @DeleteMapping("/packs/{packId}/entitlements/{tenantId}")
  @Authz("adminRevokePackEntitlement")
  public ResponseEntity<Void> adminRevokePackEntitlement(
      @PathVariable String packId,
      @PathVariable UUID tenantId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion) {
    requirePackRef(packId, "0.0.0");
    stepUp.verify(
        "adminRevokePackEntitlement",
        "pack_entitlement",
        packId + ":" + tenantId,
        Map.of(),
        assertion);
    refusing(() -> packs.revoke(tenantId, packId, operator(), actor()));
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/source-register/sync")
  @Authz("adminSyncSourceRegister")
  public ResponseEntity<Object> adminSyncSourceRegister(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion) {
    return failureAudited(() ->
        idempotency.execute(
            operator(),
            "adminSyncSourceRegister",
            key,
            Map.of(),
            HttpStatus.OK,
            () ->
                stepUp.verify(
                    "adminSyncSourceRegister", "source_register", "sync", Map.of(), assertion),
            evidence -> {
              int[] count = {0};
              refusing(() -> count[0] = packs.syncSources(operator(), actor()));
              return Map.of("entries", count[0]);
            }));
  }

  @PostMapping("/tenants")
  @Authz("adminProvisionTenant")
  public ResponseEntity<Object> adminProvisionTenant(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Provision body = bodies.bind(raw, Provision.class);
    stepUp.verify("adminProvisionTenant", "admin_request", "new", raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", body.name());
    fields.put("geography", body.geography());
    fields.put("idp", Map.of("issuer", body.idp().issuer(), "idpKey", body.idp().idpKey()));
    fields.put("verifiedDomains", body.verifiedDomains());
    fields.put("domainEvidence", body.domainEvidence());
    fields.put("firstAdminEmail", body.firstAdminEmail());
    return accepted(requests.request(Kind.TENANT_PROVISION, fields, key));
  }

  @PostMapping("/tenants/{tenantId}/idp-domains")
  @Authz("adminRequestIdpDomainsChange")
  public ResponseEntity<Object> adminRequestIdpDomainsChange(
      @PathVariable UUID tenantId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    DomainsChange body = bodies.bind(raw, DomainsChange.class);
    stepUp.verify("adminRequestIdpDomainsChange", "tenant", tenantId.toString(), raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("tenantId", tenantId.toString());
    fields.put("idpKey", body.idpKey());
    fields.put("verifiedDomains", body.verifiedDomains());
    fields.put("domainEvidence", body.domainEvidence());
    return accepted(requests.request(Kind.IDP_DOMAINS_CHANGE, fields, key));
  }

  /** Manual verification against the public listings of the standard's owner (M-08). */
  @PostMapping("/assessor-verifications")
  @Authz("adminRecordAssessorVerification")
  public ResponseEntity<Object> adminRecordAssessorVerification(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Qualification body = bodies.bind(raw, Qualification.class);
    stepUp.verify(
        "adminRecordAssessorVerification", "app_user", body.userId().toString(), raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("userId", body.userId().toString());
    fields.put("packId", body.packId());
    fields.put("qualification", body.qualification());
    fields.put("sample", body.sample());
    fields.put("verifiedUntil", body.verifiedUntil().toString());
    fields.put("evidenceNote", body.evidenceNote());
    return accepted(requests.request(Kind.ASSESSOR_QUALIFICATION, fields, key));
  }

  /** What is recorded for a person or a standard, for example to withdraw it. */
  @GetMapping("/assessor-verifications")
  @Authz("adminListAssessorVerifications")
  public Qualifications adminListAssessorVerifications(
      @RequestParam(required = false) UUID userId, @RequestParam(required = false) String packId) {
    if (userId == null && packId == null) {
      throw ApiException.badRequest("PERSON_OR_STANDARD", "Name a person or a standard");
    }
    return new Qualifications(assessors.recorded(userId, packId));
  }

  /** Taking a qualification away does not wait for a second operator. */
  @PostMapping("/assessor-verifications/{qualificationId}/withdrawal")
  @Authz("adminWithdrawAssessorVerification")
  public ResponseEntity<Void> adminWithdrawAssessorVerification(
      @PathVariable UUID qualificationId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Withdrawal body = bodies.bind(raw, Withdrawal.class);
    stepUp.verify(
        "adminWithdrawAssessorVerification",
        "assessor_qualification",
        qualificationId.toString(),
        raw,
        assertion);
    requests.withdrawQualification(qualificationId, body.reason());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/plans")
  @Authz("adminListPlans")
  public Plans adminListPlans() {
    return new Plans(plans.plans());
  }

  @PostMapping("/tenants/{tenantId}/plan-assignments")
  @Authz("adminAssignPlan")
  public ResponseEntity<Object> adminAssignPlan(
      @PathVariable UUID tenantId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    PlanAssignment body = bodies.bind(raw, PlanAssignment.class);
    stepUp.verify("adminAssignPlan", "tenant", tenantId.toString(), raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("tenantId", tenantId.toString());
    fields.put("planId", body.planId());
    fields.put("planVersion", body.planVersion());
    fields.put("trial", body.trial());
    fields.put("endsOn", body.endsOn() == null ? null : body.endsOn().toString());
    return accepted(requests.request(Kind.PLAN_ASSIGNMENT, fields, key));
  }

  @PostMapping("/operators/{operatorId}/credential-resets")
  @Authz("adminRequestOperatorCredentialReset")
  public ResponseEntity<Object> adminRequestOperatorCredentialReset(
      @PathVariable UUID operatorId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    ResetReason body = bodies.bind(raw, ResetReason.class);
    stepUp.verify(
        "adminRequestOperatorCredentialReset",
        "platform_operator",
        operatorId.toString(),
        raw,
        assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("operatorId", operatorId.toString());
    fields.put("reason", body.reason());
    return accepted(requests.request(Kind.OPERATOR_CREDENTIAL_RESET, fields, key));
  }

  /** A pending operator asks a platform administrator to activate it (review 1.3c H1). */
  @PostMapping("/me/activation-requests")
  @Authz("adminRequestActivation")
  public ResponseEntity<Object> adminRequestActivation(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    Reason body = bodies.bind(raw, Reason.class);
    UUID self = operator();
    stepUp.verify("adminRequestActivation", "platform_operator", self.toString(), raw, assertion);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("operatorId", self.toString());
    fields.put("reason", body.reason());
    return accepted(requests.request(Kind.OPERATOR_ACTIVATION, fields, key));
  }

  private static ResponseEntity<Object> accepted(Map<String, Object> view) {
    Map<String, Object> body = new HashMap<>();
    body.put("reviewId", view.get("requestId"));
    body.put("request", view);
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
  }

  private static void requirePackRef(String packId, String packVersion) {
    if (!packId.matches(PACK_ID) || !packVersion.matches(VERSION)) {
      throw ApiException.notFound();
    }
  }

  /**
   * A pack action that failed (not refused) rolls back with its idempotency transaction, and with
   * it the operator's denied row written on the joined connection; the failure is recorded here
   * after the rollback, in its own transaction (gate 21 review M1).
   */
  private ResponseEntity<Object> failureAudited(
      java.util.function.Supplier<ResponseEntity<Object>> call) {
    boolean answered = false;
    try {
      ResponseEntity<Object> response = call.get();
      answered = true;
      return response;
    } catch (ApiException e) {
      answered = true; // a refusal: audited where it was raised
      throw e;
    } finally {
      if (!answered) {
        audit.recordPlatform(
            "adminPackAction",
            AuditOutcome.FAILURE,
            Map.of("operator", operator().toString(), "code", "INTERNAL_ERROR"));
      }
    }
  }

  /** Maps pack refusals to 404 (unknown) or 422 with the stable code. */
  private void refusing(Runnable work) {
    try {
      work.run();
    } catch (PackAdministration.Refused e) {
      audit.recordPlatform(
          "adminPackAction",
          AuditOutcome.DENIED,
          Map.of("operator", operator().toString(), "code", e.code()));
      if ("NOT_FOUND".equals(e.code())) {
        throw ApiException.notFound();
      }
      throw AdminRequests.refused(e.code(), "The pack action was refused: " + e.code());
    }
  }

  private static UUID operator() {
    return OperatorContextHolder.require().operatorId();
  }

  /** The acting operator's identifier for the pack audit trail (email, else subject). */
  private static String actor() {
    OperatorContext op = OperatorContextHolder.require();
    return op.identities().stream()
        .filter(i -> i.startsWith("email:"))
        .findFirst()
        .orElse(op.identities().stream().sorted().findFirst().orElseThrow());
  }
}
