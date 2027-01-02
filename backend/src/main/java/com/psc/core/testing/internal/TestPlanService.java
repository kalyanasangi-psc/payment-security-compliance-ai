package com.psc.core.testing.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quotas;
import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.TestProfile;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testing.RequiredTests;
import com.psc.core.testing.internal.PlanContent.Limits;
import com.psc.core.testing.internal.PlanContent.PlannedTest;
import com.psc.core.testing.internal.PlanContent.Window;
import com.psc.core.testing.internal.TestNeeds.Need;
import com.psc.core.testing.internal.TestNeeds.State;
import com.psc.core.testing.internal.persistence.TestPlanStore;
import com.psc.core.testing.internal.persistence.TestPlanStore.Authorization;
import com.psc.core.testing.internal.persistence.TestPlanStore.Plan;
import com.psc.core.testing.internal.persistence.TestPlanStore.Proof;
import com.psc.core.testing.internal.persistence.TestPlanStore.Revision;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plans and permissions of security tests (ADR-0022). Starting is hard: a testing signatory signs
 * the exact plan and a third person approves it. Stopping is easy: it needs neither.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TestPlanService {

  static final Duration LONGEST_WINDOW = Duration.ofDays(14);
  static final Duration AHEAD = Duration.ofDays(90);
  static final int PROOFS_PER_HOUR = 20;
  private static final Duration PROOF_TIME = Duration.ofDays(7);
  private static final SecureRandom RANDOM = new SecureRandom();

  static final Set<Role> PLANNERS =
      Set.of(Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.SECURITY_TESTER);

  static final Set<Role> STOPPERS =
      Set.of(
          Role.ORG_ADMIN,
          Role.COMPLIANCE_MANAGER,
          Role.SECURITY_MANAGER,
          Role.PRODUCT_OWNER,
          Role.SECURITY_TESTER,
          Role.INTERNAL_ASSESSOR);

  // ---------- Views ----------

  record ProfileView(String profileId, int maxRequestsPerSecond) {}

  record TestView(
      String testId,
      String objective,
      String methodology,
      List<String> requirementIds,
      String tool,
      String toolName,
      List<ProfileView> profiles,
      String frequency,
      String limitations,
      String state,
      String blockedCode,
      String blockedReason,
      boolean inPlan,
      List<RequiredTests.Attribute> attributes) {

    TestView {
      attributes = List.copyOf(attributes);
      requirementIds = List.copyOf(requirementIds);
      profiles = List.copyOf(profiles);
    }
  }

  record TestsView(List<TestView> items, List<String> targets, boolean mayPlan) {

    TestsView {
      items = List.copyOf(items);
      targets = List.copyOf(targets);
    }
  }

  record ProofView(
      UUID ownershipProofId,
      String target,
      String method,
      String location,
      String challenge,
      String status,
      String checkedAt,
      String expiresAt) {}

  record TargetView(String target, String proofStatus, ProofView proof) {}

  record AuthorizationView(
      UUID authorizationId,
      int revision,
      String state,
      String signedBy,
      String signedAt,
      String validUntil,
      String documentSha256,
      String approvedBy,
      String approvedAt,
      UUID reviewId,
      boolean mayRevoke) {}

  record PlanView(
      UUID testPlanId,
      UUID assessmentId,
      int revision,
      String planDigest,
      List<PlannedTest> tests,
      List<TargetView> targets,
      Window window,
      Limits limits,
      boolean intrusive,
      String status,
      AuthorizationView authorization,
      boolean authoredByMe,
      String lastAuthor,
      String updatedAt,
      boolean maySign,
      String signRefusal,
      String etag) {

    PlanView {
      tests = List.copyOf(tests);
      targets = List.copyOf(targets);
    }
  }

  /** What a person entered. */
  record Entered(
      List<TestChoice> tests,
      List<String> targets,
      OffsetDateTime notBefore,
      OffsetDateTime notAfter,
      Limits limits) {

    Entered {
      tests = List.copyOf(tests);
      targets = List.copyOf(targets);
    }
  }

  record TestChoice(String testId, String profileId) {}

  private final TestPlanStore store;
  private final TestNeeds needs;
  private final PracticeTarget practice;
  private final VersionLookup versions;
  private final PackCatalogue packs;
  private final ReviewTasks reviews;
  private final Members members;
  private final EvidenceDirectory evidence;
  private final Guardrails guardrails;
  private final StepUp stepUp;
  private final Quotas quotas;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Clock clock;
  private final boolean enabled;

  TestPlanService(
      TestPlanStore store,
      TestNeeds needs,
      PracticeTarget practice,
      VersionLookup versions,
      PackCatalogue packs,
      ReviewTasks reviews,
      Members members,
      EvidenceDirectory evidence,
      Guardrails guardrails,
      StepUp stepUp,
      Quotas quotas,
      AuditLog audit,
      JsonMapper json,
      Clock clock,
      @Value("${psc.testing.enabled:true}") boolean enabled) {
    this.store = store;
    this.needs = needs;
    this.practice = practice;
    this.versions = versions;
    this.packs = packs;
    this.reviews = reviews;
    this.members = members;
    this.evidence = evidence;
    this.guardrails = guardrails;
    this.stepUp = stepUp;
    this.quotas = quotas;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
    this.enabled = enabled;
  }

  // ---------- What is needed ----------

  TestsView tests(UUID assessmentId) {
    VersionContext version = current(assessmentId);
    PlanContent plan = store.planOf(version.versionId()).map(needs::content).orElse(null);
    return new TestsView(
        needs.of(version).stream().map(n -> view(n, plan)).toList(),
        practice.addresses(),
        enabled && !version.immutable() && TenantContextHolder.require().hasAnyRole(PLANNERS));
  }

  /** Records that a test cannot be done, or that it can again. */
  TestView setBlocked(
      UUID assessmentId, String testId, boolean blocked, String code, String reason) {
    VersionContext version = open(assessmentId);
    Need need =
        needs.of(version).stream()
            .filter(n -> n.test().testId().equals(testId))
            .findFirst()
            .orElseThrow(ApiException::notFound);
    if (blocked) {
      if (code == null || reason == null || reason.strip().length() < 10) {
        throw ApiException.badRequest("INVALID_REQUEST", "Say why the test cannot be done");
      }
      List<Map<String, String>> wording = guardrails.freeText(reason);
      if (!wording.isEmpty()) {
        throw ApiException.rejected("Rejected by compliance guardrails", wording);
      }
      if (need.state() == State.NOT_NEEDED || need.state() == State.BLOCKED) {
        throw ApiException.conflict("NO_CHANGE", "The test is not needed or blocked already");
      }
      if (need.block() != null) {
        store.unblock(need.block().id()); // the platform's own, from before it had a tool
      }
      store.block(
          version.versionId(),
          testId,
          need.test().definition().requirementIds(),
          code,
          reason.strip(),
          me());
      // Whoever permitted the plan did so with this test in it.
      store
          .planOf(version.versionId())
          .filter(p -> needs.content(p).contains(testId))
          .map(this::lockAndCancelReview)
          .flatMap(p -> store.latestAuthorization(p.id()))
          .filter(Authorization::live)
          .ifPresent(a -> endPermission(a, "test_blocked"));
    } else {
      if (!TestNeeds.byPerson(need.block())) {
        throw ApiException.conflict("NO_CHANGE", "Nobody marked this test as blocked");
      }
      store.unblock(need.block().id());
    }
    needs.refresh(version.versionId());
    audit.record(
        "setTestBlocked",
        AuditOutcome.SUCCESS,
        "assessment_version",
        version.versionId().toString(),
        Map.of(
            "testId",
            testId,
            "blocked",
            String.valueOf(blocked),
            "reasonCode",
            blocked ? code : "none"));
    return tests(assessmentId).items().stream()
        .filter(t -> t.testId().equals(testId))
        .findFirst()
        .orElseThrow();
  }

  // ---------- Plans ----------

  List<PlanView> plans(UUID assessmentId) {
    VersionContext version = current(assessmentId);
    return store.planOf(version.versionId()).map(p -> view(p, version)).stream().toList();
  }

  PlanView plan(UUID planId) {
    Plan plan = visible(planId);
    return view(plan, versions.byId(plan.versionId()).orElseThrow());
  }

  PlanView create(UUID assessmentId, Entered entered) {
    requireOn();
    VersionContext version = open(assessmentId);
    if (store.planOf(version.versionId()).isPresent()) {
      throw ApiException.conflict(
          "TEST_PLAN_EXISTS", "This assessment has a test plan; change that one");
    }
    quotas.requireActivePlan();
    UUID id = UUID.randomUUID();
    PlanContent content = content(id, 1, version, entered);
    store.insertPlan(id, assessmentId, version.versionId(), version.productId());
    return write("createTestPlan", version, content, entered);
  }

  /** The next revision; the signature and approval of the earlier one end with it. */
  PlanView update(UUID planId, Entered entered, String ifMatch) {
    requireOn();
    Plan seen = visible(planId);
    VersionContext version = open(seen.assessmentId());
    if (!version.versionId().equals(seen.versionId())) {
      throw closed();
    }
    Plan plan = lockAndCancelReview(seen);
    requireEtag(plan, ifMatch);
    PlanContent content = content(planId, plan.revision() + 1, version, entered);
    if (content.same(needs.content(plan))) {
      throw ApiException.conflict("NO_CHANGE", "The plan already says this");
    }
    return write("updateTestPlan", version, content, entered);
  }

  private PlanView write(
      String action, VersionContext version, PlanContent content, Entered entered) {
    UUID id = UUID.fromString(content.planId());
    String text = json.writeValueAsString(content);
    String digest = sha256(text);
    Map<String, String> details = new HashMap<>();
    details.put("revision", Integer.toString(content.revision()));
    details.put("planDigest", digest);
    store
        .latestAuthorization(id)
        .filter(Authorization::live)
        .ifPresent(a -> details.put("endedAuthorizationId", a.id().toString()));
    store.insertRevision(
        new Revision(
            id,
            content.revision(),
            text,
            digest,
            content.tests().stream().map(PlannedTest::tool).distinct().sorted().toList(),
            entered.notBefore(),
            entered.notAfter(),
            me()));
    needs.refresh(version.versionId());
    record(action, id, details);
    return view(store.plan(id).orElseThrow(), version);
  }

  private PlanContent content(UUID planId, int revision, VersionContext version, Entered entered) {
    List<Map<String, String>> problems = new ArrayList<>();
    Map<String, Need> known =
        needs.of(version).stream()
            .collect(Collectors.toMap(n -> n.test().testId(), Function.identity()));
    List<PlannedTest> tests = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int fastest = entered.limits().requestsPerSecond();
    for (TestChoice choice : entered.tests()) {
      Need need = known.get(choice.testId());
      if (need == null || need.state() == State.NOT_NEEDED || !seen.add(choice.testId())) {
        problems.add(problem("TEST_NOT_NEEDED", "The assessment does not need this test"));
        continue;
      }
      if (need.state() == State.BLOCKED) {
        problems.add(problem("TEST_BLOCKED", "Test " + choice.testId() + " is blocked"));
        continue;
      }
      Optional<TestProfile> profile =
          need.test().profiles().stream()
              .filter(p -> p.profileId().equals(choice.profileId()))
              .findFirst();
      if (profile.isEmpty()) {
        problems.add(
            problem("PROFILE_NOT_ALLOWED", "Only the harmless profiles of the pack are offered"));
        continue;
      }
      int most = profile.get().maxRequestsPerSecond();
      if (most > 0 && fastest > most) {
        problems.add(
            problem(
                "TOO_FAST",
                "Test " + choice.testId() + " allows at most " + most + " requests a second"));
      }
      tests.add(new PlannedTest(choice.testId(), need.test().tool().toolId(), choice.profileId()));
    }
    if (!practice.addresses().containsAll(entered.targets())) {
      problems.add(
          problem(
              "TARGET_NOT_ALLOWED", "Only the practice website of this platform can be tested"));
    }
    OffsetDateTime now = OffsetDateTime.now(clock);
    if (!entered.notAfter().isAfter(entered.notBefore())
        || !entered.notAfter().isAfter(now)
        || Duration.between(entered.notBefore(), entered.notAfter()).compareTo(LONGEST_WINDOW) > 0
        || entered.notAfter().isAfter(now.plus(AHEAD))) {
      problems.add(
          problem(
              "WINDOW_NOT_ALLOWED",
              "The time window ends in the future, within 90 days, and is at most 14 days long"));
    }
    if (!problems.isEmpty()) {
      throw ApiException.rejected("The test plan is not possible", problems);
    }
    tests.sort(java.util.Comparator.comparing(PlannedTest::testId));
    return new PlanContent(
        PlanContent.FORMAT,
        planId.toString(),
        revision,
        version.versionId().toString(),
        tests,
        entered.targets().stream().distinct().sorted().toList(),
        new Window(text(entered.notBefore()), text(entered.notAfter())),
        entered.limits());
  }

  // ---------- Control over the target ----------

  ProofView startProof(UUID planId, String target, String method) {
    requireOn();
    Plan plan = visible(planId);
    open(plan.assessmentId());
    if (!"http_file".equals(method)) {
      throw ApiException.badRequest(
          "METHOD_NOT_AVAILABLE", "Only the proof by a file on the website is available so far");
    }
    if (!needs.content(plan).targets().contains(target) || !practice.addresses().contains(target)) {
      throw ApiException.badRequest("TARGET_NOT_ALLOWED", "The address is not in the test plan");
    }
    if (store.proofsLastHour(plan.productId()) >= PROOFS_PER_HOUR) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS,
          "TOO_MANY_PROOFS",
          "Too many proofs were started in the last hour. Try again later");
    }
    byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    UUID id = UUID.randomUUID();
    store.insertProof(
        id,
        plan.productId(),
        target,
        Base64.getUrlEncoder().withoutPadding().encodeToString(random),
        me());
    record(
        "startOwnershipProof",
        planId,
        Map.of("proofId", id.toString(), "target", target, "method", method));
    return view(store.proof(id).orElseThrow());
  }

  /** The proof to look for; the look itself happens without a transaction. */
  Proof openProof(UUID proofId) {
    requireOn();
    Proof proof =
        store
            .proof(proofId)
            .filter(p -> TenantContextHolder.require().canAccessProduct(p.productId()))
            .orElseThrow(ApiException::notFound);
    if ("verified".equals(proof.status())
        || proof.createdAt().plus(PROOF_TIME).isBefore(OffsetDateTime.now(clock))) {
      throw ApiException.conflict("PROOF_OVER", "This proof is done or too old; start a new one");
    }
    return proof;
  }

  ProofView settleProof(UUID proofId, boolean holds) {
    Proof proof = openProof(proofId);
    store.settleProof(proofId, holds);
    audit.record(
        "verifyOwnershipProof",
        holds ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE,
        "target_ownership_proof",
        proofId.toString(),
        Map.of("target", proof.target()));
    return view(store.proof(proofId).orElseThrow());
  }

  // ---------- Permission ----------

  record Signature(String planDigest, UUID signedDocumentUploadId, OffsetDateTime validUntil) {}

  Map<String, Object> sign(
      UUID planId, Signature signature, String ifMatch, JsonNode raw, String assertion) {
    requireOn();
    Plan seen = visible(planId);
    VersionContext version = versions.byId(seen.versionId()).orElseThrow();
    versions.lockShared(seen.versionId());
    Plan plan = lock(planId);
    requireEtag(plan, ifMatch);
    if (!plan.digest().equals(signature.planDigest())) {
      throw ApiException.conflict("TEST_PLAN_CHANGED", "The test plan changed; load it again");
    }
    Refusal refusal = signRefusal(plan, version);
    if (refusal != null) {
      if (refusal == Refusal.AUTHOR || refusal == Refusal.NOT_SIGNATORY) {
        audit.recordIndependently(
            "signTestAuthorization",
            AuditOutcome.DENIED,
            "test_plan",
            planId.toString(),
            Map.of("reason", refusal.name().toLowerCase(Locale.ROOT)));
      }
      throw refusal.exception();
    }
    OffsetDateTime now = OffsetDateTime.now(clock);
    if (signature.validUntil().isBefore(plan.notAfter())
        || signature.validUntil().isAfter(now.plus(AHEAD).minusMinutes(5))) {
      throw ApiException.badRequest(
          "VALIDITY_NOT_ALLOWED",
          "The permission is valid until the end of the time window or later, at most 90 days");
    }
    EvidenceDirectory.HandedIn document =
        evidence
            .acceptedUpload(plan.versionId(), signature.signedDocumentUploadId())
            .filter(d -> d.uploadedBy().equals(me()))
            .orElseThrow(() ->
                ApiException.conflict(
                    "DOCUMENT_NOT_ACCEPTED",
                    "Upload the signed document yourself and wait until it is checked"));
    Map<String, Object> bound = new LinkedHashMap<>();
    bound.put("ifMatch", ifMatch);
    bound.put("request", raw);
    Map<String, String> details =
        new HashMap<>(
            stepUp.verify(
                "signTestAuthorization", "test_plan", planId.toString(), bound, assertion));
    UUID id = UUID.randomUUID();
    store.insertAuthorization(
        id,
        plan,
        signature.signedDocumentUploadId(),
        document.sha256(),
        me(),
        signature.validUntil());
    UUID review =
        reviews.raise(
            new ReviewTasks.NewTask(
                plan.assessmentId(),
                plan.versionId(),
                plan.productId(),
                ReviewKind.TEST_PLAN_APPROVAL,
                "test_plan",
                planId.toString(),
                me(),
                Map.of("authorizationId", id.toString(), "planDigest", plan.digest())));
    needs.refresh(plan.versionId());
    details.put("authorizationId", id.toString());
    details.put("reviewId", review.toString());
    details.put("planDigest", plan.digest());
    details.put("documentSha256", document.sha256());
    details.put("validUntil", text(signature.validUntil()));
    record("signTestAuthorization", planId, details);
    return Map.of("authorizationId", id.toString(), "reviewId", review.toString());
  }

  /** Why the caller cannot sign the plan now. */
  private enum Refusal {
    CLOSED("The assessment version is closed"),
    SIGNED("The plan is signed already"),
    AUTHOR("Whoever wrote the plan cannot sign it"),
    NOT_SIGNATORY("Two administrators have to name you as testing signatory first"),
    BLOCKED_TEST("The plan contains a test that is blocked or not needed any more"),
    WINDOW_OVER("The time window is over"),
    PROOF_MISSING("Control over a target is not proven, or the proof is too old");

    private final String message;

    Refusal(String message) {
      this.message = message;
    }

    ApiException exception() {
      return this == AUTHOR || this == NOT_SIGNATORY
          ? ApiException.forbidden(
              this == AUTHOR ? "SOD_VIOLATION" : "NOT_TESTING_SIGNATORY", message)
          : ApiException.conflict("TEST_PLAN_" + name(), message);
    }
  }

  private Refusal signRefusal(Plan plan, VersionContext version) {
    if (version.immutable() || !enabled) {
      return Refusal.CLOSED;
    }
    if (store.latestAuthorization(plan.id()).filter(Authorization::live).isPresent()) {
      return Refusal.SIGNED;
    }
    if (members.samePeople(plan.authors()).contains(me())) {
      return Refusal.AUTHOR;
    }
    if (!members.testingSignatory(me())) {
      return Refusal.NOT_SIGNATORY;
    }
    return notReady(plan, version);
  }

  /** What has to be so when the plan is signed and still when it is approved. */
  private Refusal notReady(Plan plan, VersionContext version) {
    PlanContent content = needs.content(plan);
    Map<String, Need> known =
        needs.of(version).stream()
            .collect(Collectors.toMap(n -> n.test().testId(), Function.identity()));
    boolean runnable =
        content.tests().stream()
            .allMatch(t -> {
              Need need = known.get(t.testId());
              return need != null
                  && need.state() != State.BLOCKED
                  && need.state() != State.NOT_NEEDED
                  && need.test().tool().toolId().equals(t.tool());
            });
    if (!runnable) {
      return Refusal.BLOCKED_TEST;
    }
    if (!plan.notAfter().isAfter(OffsetDateTime.now(clock))) {
      return Refusal.WINDOW_OVER;
    }
    Set<String> proven =
        store.proofs(plan.productId(), content.targets()).stream()
            .filter(Proof::valid)
            .map(Proof::target)
            .collect(Collectors.toSet());
    return proven.containsAll(content.targets())
            && practice.addresses().containsAll(content.targets())
        ? null
        : Refusal.PROOF_MISSING;
  }

  /** Neither the authors nor the signatory decide (the signatory is also the requester). */
  Set<UUID> conflicted(ReviewTasks.Task task) {
    Set<UUID> result = new HashSet<>();
    store.plan(UUID.fromString(task.subjectRef())).ifPresent(p -> result.addAll(p.authors()));
    store.authorization(authorizationId(task)).ifPresent(a -> result.add(a.signedBy()));
    return members.samePeople(result);
  }

  void decide(ReviewTasks.Task task, boolean approve, UUID by) {
    UUID planId = UUID.fromString(task.subjectRef());
    Plan plan = lock(planId);
    Authorization signed = store.authorization(authorizationId(task)).orElseThrow();
    boolean waits = "signed".equals(signed.status()) && signed.digest().equals(plan.digest());
    if (approve) {
      requireOn();
      VersionContext version = versions.byId(plan.versionId()).orElseThrow();
      if (!members.testingSignatory(signed.signedBy())) {
        throw ApiException.conflict(
            "NOT_TESTING_SIGNATORY", "The person who signed may no longer sign");
      }
      if (!waits) {
        throw ApiException.conflict(
            "TEST_PLAN_CHANGED", "The plan or its signature is no longer the same");
      }
      if (evidence.acceptedUpload(plan.versionId(), signed.documentId()).isEmpty()) {
        throw ApiException.conflict(
            "DOCUMENT_NOT_ACCEPTED", "The signed document was replaced since the signature");
      }
      Refusal refusal = notReady(plan, version);
      if (refusal != null) {
        throw refusal.exception();
      }
      if (!store.approve(signed.id(), by)) {
        throw ApiException.conflict("TEST_PLAN_CHANGED", "The test plan changed; load it again");
      }
    } else if (waits) { // a signature that ended by itself leaves only the review to close
      store.end(signed.id(), "rejected", by);
    }
    needs.refresh(plan.versionId());
    record(
        "decideTestAuthorization",
        planId,
        Map.of(
            "authorizationId", signed.id().toString(),
            "reviewId", task.reviewId().toString(),
            "planDigest", plan.digest(),
            "decision", approve ? "approve" : "reject"));
  }

  ReviewOutcomes.Subject describe(ReviewTasks.Task task) {
    Plan plan = store.plan(UUID.fromString(task.subjectRef())).orElseThrow(ApiException::notFound);
    Authorization a =
        store.authorization(authorizationId(task)).orElseThrow(ApiException::notFound);
    // The text that was signed, also when the plan has changed since.
    PlanContent content = needs.read(store.content(a.planId(), a.revision()));
    List<ReviewOutcomes.Detail> details = new ArrayList<>();
    for (PlannedTest t : content.tests()) {
      details.add(
          new ReviewOutcomes.Detail(
              "test", t.testId() + " (" + t.tool() + ", " + t.profileId() + ")"));
    }
    content.targets().forEach(t -> details.add(new ReviewOutcomes.Detail("target", t)));
    details.add(new ReviewOutcomes.Detail("not_before", content.window().notBefore()));
    details.add(new ReviewOutcomes.Detail("not_after", content.window().notAfter()));
    Limits limits = content.limits();
    details.add(
        new ReviewOutcomes.Detail(
            "requests_per_second", Integer.toString(limits.requestsPerSecond())));
    details.add(new ReviewOutcomes.Detail("max_requests", Integer.toString(limits.maxRequests())));
    details.add(new ReviewOutcomes.Detail("max_minutes", Integer.toString(limits.maxMinutes())));
    String signer = members.emails(Set.of(a.signedBy())).get(a.signedBy());
    details.add(new ReviewOutcomes.Detail("signed_by", signer == null ? "" : signer));
    details.add(new ReviewOutcomes.Detail("signed_at", text(a.signedAt())));
    details.add(new ReviewOutcomes.Detail("valid_until", text(a.validUntil())));
    evidence
        .acceptedUpload(a.versionId(), a.documentId())
        .ifPresentOrElse(
            d -> {
              details.add(new ReviewOutcomes.Detail("document_name", d.fileName()));
              details.add(new ReviewOutcomes.Detail("document_at", text(d.at())));
            },
            () -> details.add(new ReviewOutcomes.Detail("document_since", "changed")));
    details.add(new ReviewOutcomes.Detail("document_sha256", a.documentSha256()));
    details.add(new ReviewOutcomes.Detail("plan_digest", a.digest()));
    if (plan.revision() != a.revision()) {
      details.add(new ReviewOutcomes.Detail("plan_since", "changed"));
    }
    return new ReviewOutcomes.Subject(null, details);
  }

  private static UUID authorizationId(ReviewTasks.Task task) {
    return UUID.fromString(task.payload().path("authorizationId").asString());
  }

  // ---------- Stopping ----------

  /** Ends one permission; returns the version of the assessment. */
  UUID revoke(UUID authorizationId) {
    Authorization a =
        store
            .authorization(authorizationId)
            .filter(x -> TenantContextHolder.require().canAccessProduct(x.productId()))
            .orElseThrow(ApiException::notFound);
    if (!stop(a, true, "revoked_by_person")) {
      throw ApiException.conflict("AUTHORIZATION_ENDED", "This permission has ended already");
    }
    return a.versionId();
  }

  /** Every permission of the company, also of products the caller does not look after. */
  List<Authorization> live() {
    return store.liveAuthorizations();
  }

  boolean stopInEmergency(Authorization a) {
    return stop(a, false, "emergency_stop");
  }

  void recordEmergency(int ended, int left, String reason) {
    Map<String, String> details = new HashMap<>();
    details.put("ended", Integer.toString(ended));
    details.put("left", Integer.toString(left));
    // The checksum of a card number is as good as the number: everybody can try them all.
    if (reason != null && DlpRuleset.packaged().prohibited(reason)) {
      details.put("reason", "withheld");
    } else if (reason != null && !reason.isBlank()) {
      details.put("reasonSha256", sha256(reason));
      details.put("reasonLength", Integer.toString(reason.length()));
    }
    audit.record(
        "emergencyStopTenantTesting",
        left == 0 ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE,
        "tenant",
        TenantContextHolder.require().tenantId().toString(),
        Map.copyOf(details));
  }

  /** For a version that closes: nobody may test for it any more. */
  void close(UUID versionId) {
    store
        .planOf(versionId)
        .flatMap(p -> store.latestAuthorization(p.id()))
        .filter(Authorization::live)
        .ifPresent(a -> stop(a, false, "assessment_closed"));
  }

  /**
   * Ends a permission and nothing else: neither the pack nor the state of the assessment may keep
   * it alive, so the testing states follow in a transaction of their own ({@link TestingSteps}).
   *
   * @param onlyThis or whichever permission of the plan counts by now
   */
  private boolean stop(Authorization seen, boolean onlyThis, String why) {
    reviews.cancel(seen.versionId(), ReviewKind.TEST_PLAN_APPROVAL, seen.planId().toString());
    store.lockPlan(seen.planId());
    reviews.cancel(seen.versionId(), ReviewKind.TEST_PLAN_APPROVAL, seen.planId().toString());
    Authorization a = store.latestAuthorization(seen.planId()).orElseThrow();
    if (!a.live() || (onlyThis && !a.id().equals(seen.id()))) {
      return false;
    }
    endPermission(a, why);
    return true;
  }

  private void endPermission(Authorization a, String why) {
    store.end(a.id(), "revoked", me());
    record(
        "revokeTestAuthorization",
        a.planId(),
        Map.of("authorizationId", a.id().toString(), "reason", why));
  }

  // ---------- Helpers ----------

  private VersionContext current(UUID assessmentId) {
    return versions
        .current(assessmentId)
        .filter(v -> TenantContextHolder.require().canAccessProduct(v.productId()))
        .orElseThrow(ApiException::notFound);
  }

  /** The current version, locked against being closed. */
  private VersionContext open(UUID assessmentId) {
    VersionContext version = current(assessmentId);
    if (versions.lockShared(version.versionId())) {
      throw closed();
    }
    return version;
  }

  private static ApiException closed() {
    return ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
  }

  private Plan visible(UUID planId) {
    return store
        .plan(planId)
        .filter(p -> TenantContextHolder.require().canAccessProduct(p.productId()))
        .orElseThrow(ApiException::notFound);
  }

  private Plan lock(UUID planId) {
    store.lockPlan(planId);
    return store.plan(planId).orElseThrow(ApiException::notFound);
  }

  /**
   * For whatever ends the permission. A decision locks the review and then the plan, so the review
   * goes first here too; the second time is for one that was raised just before the lock.
   */
  private Plan lockAndCancelReview(Plan plan) {
    reviews.cancel(plan.versionId(), ReviewKind.TEST_PLAN_APPROVAL, plan.id().toString());
    Plan locked = lock(plan.id());
    reviews.cancel(plan.versionId(), ReviewKind.TEST_PLAN_APPROVAL, plan.id().toString());
    return locked;
  }

  private void requireOn() {
    if (!enabled) {
      throw ApiException.conflict("TESTING_OFF", "Security testing is switched off");
    }
  }

  static String etag(Plan plan) {
    return "\"tp-" + plan.revision() + "\"";
  }

  private static void requireEtag(Plan plan, String ifMatch) {
    if (!etag(plan).equals(ifMatch)) {
      throw new ApiException(
          HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED", "The resource has changed");
    }
  }

  private void record(String action, UUID planId, Map<String, String> details) {
    audit.record(action, AuditOutcome.SUCCESS, "test_plan", planId.toString(), Map.copyOf(details));
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static Map<String, String> problem(String code, String message) {
    return Map.of("code", code, "message", message);
  }

  private static TestView view(Need n, PlanContent plan) {
    var d = n.test().definition();
    boolean blocked = n.state() == State.BLOCKED;
    boolean byPerson = TestNeeds.byPerson(n.block());
    return new TestView(
        d.testId(),
        d.objective(),
        d.methodology(),
        n.requirementIds(),
        n.test().tool() == null ? null : n.test().tool().toolId(),
        n.test().tool() == null ? null : n.test().tool().name(),
        n.test().profiles().stream()
            .map(p -> new ProfileView(p.profileId(), p.maxRequestsPerSecond()))
            .toList(),
        d.frequency(),
        d.limitations(),
        n.state().api(),
        !blocked ? null : byPerson ? n.block().code() : "tool_not_enabled",
        !blocked ? null : byPerson ? n.block().reason() : n.test().unavailable(),
        plan != null && plan.contains(d.testId()),
        TestNeeds.attributes(n, plan));
  }

  private PlanView view(Plan plan, VersionContext version) {
    PlanContent content = needs.content(plan);
    Map<String, Proof> proofs =
        store.proofs(plan.productId(), content.targets()).stream()
            .collect(Collectors.toMap(Proof::target, Function.identity()));
    Optional<Authorization> authorization = store.latestAuthorization(plan.id());
    Set<UUID> people = new HashSet<>();
    people.add(plan.lastAuthor());
    authorization.ifPresent(a -> {
      people.add(a.signedBy());
      people.add(a.approvedBy());
    });
    people.removeIf(Objects::isNull);
    Map<UUID, String> emails = members.emails(people);
    Refusal refusal = signRefusal(plan, version);
    return new PlanView(
        plan.id(),
        plan.assessmentId(),
        plan.revision(),
        plan.digest(),
        content.tests(),
        content.targets().stream()
            .map(t -> {
              ProofView proof = proofs.containsKey(t) ? view(proofs.get(t)) : null;
              return new TargetView(t, proof == null ? "missing" : proof.status(), proof);
            })
            .toList(),
        content.window(),
        content.limits(),
        false,
        authorization.filter(TestNeeds::permits).isPresent()
            ? "authorized"
            : "awaiting_authorization",
        authorization.map(a -> view(a, plan, emails)).orElse(null),
        plan.authors().contains(me()),
        emails.get(plan.lastAuthor()),
        text(plan.updatedAt()),
        refusal == null,
        refusal == null ? null : refusal.name().toLowerCase(java.util.Locale.ROOT),
        etag(plan));
  }

  private AuthorizationView view(Authorization a, Plan plan, Map<UUID, String> emails) {
    TenantContext context = TenantContextHolder.require();
    UUID review =
        "signed".equals(a.status())
            ? reviews.live(plan.versionId()).stream()
                .filter(t ->
                    t.kind() == ReviewKind.TEST_PLAN_APPROVAL
                        && t.subjectRef().equals(plan.id().toString()))
                .map(ReviewTasks.LiveTask::reviewId)
                .findFirst()
                .orElse(null)
            : null;
    return new AuthorizationView(
        a.id(),
        a.revision(),
        a.live() && a.expired() ? "expired" : a.status(),
        emails.get(a.signedBy()),
        text(a.signedAt()),
        text(a.validUntil()),
        a.documentSha256(),
        a.approvedBy() == null ? null : emails.get(a.approvedBy()),
        text(a.approvedAt()),
        review,
        a.live() && context.hasAnyRole(STOPPERS));
  }

  private static ProofView view(Proof p) {
    return new ProofView(
        p.id(),
        p.target(),
        p.method(),
        PracticeTarget.location(p.target(), p.id()),
        p.challenge(),
        "verified".equals(p.status()) && !p.valid() ? "expired" : p.status(),
        text(p.checkedAt()),
        text(p.expiresAt()));
  }

  private static String text(OffsetDateTime time) {
    return time == null
        ? null
        : time.withOffsetSameInstant(ZoneOffset.UTC)
            .truncatedTo(ChronoUnit.SECONDS)
            .toInstant()
            .toString();
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
