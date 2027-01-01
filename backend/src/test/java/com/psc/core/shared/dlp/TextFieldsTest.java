package com.psc.core.shared.dlp;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.OpenApiSchemas;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every text a caller can send is accounted for (FR-ING-04): a new text field in the contract makes
 * this test fail until somebody says where its check for card data and secrets is tested.
 */
class TextFieldsTest {

  /** The test that sends prohibited data into the field. */
  private static final Map<String, String[]> TESTED = new TreeMap<>();

  /** Fields that hold no free text, and why nothing prohibited can be stored through them. */
  private static final Map<String, String> NOT_TEXT = new TreeMap<>();

  private static final Set<String> NOT_BUILT =
      Set.of(
          "adminApproveIntrusiveProfiles",
          "adminRequestSupportAccess",
          "createSignedExport",
          "decideSupportAccess");

  private static void tested(String test, String method, String... fields) {
    for (String field : fields) {
      TESTED.put(field, new String[] {test, method});
    }
  }

  private static void notText(String why, String... fields) {
    for (String field : fields) {
      NOT_TEXT.put(field, why);
    }
  }

  static {
    tested(
        "evidence.StoredTextTest",
        "namesAreRefused",
        "createOrganization.name",
        "createProduct.name",
        "createEnvironment.name");
    tested(
        "evidence.StoredTextTest",
        "reasonsForANewKeyAreRefused",
        "requestStepUpRecovery.reason",
        "decideStepUpRecovery.outOfBandVerification.reference");
    tested(
        "evidence.StoredTextTest",
        "reasonsInAnAssessmentAreRefused",
        "createAssessment.name",
        "transitionAssessmentLifecycle.rationale",
        "requestNewAssessmentVersion.reason",
        "proposeRequirementStatus.rationale",
        "acceptRequirementConclusion.comment",
        "recordCustomerFact.component");
    tested(
        "assessment.AssessmentWorkViewsTest",
        "textWithProhibitedDataIsRefusedAndNotStored",
        "proposeScopeDecision.componentRef",
        "proposeScopeDecision.justification",
        "decideReview.rationale");
    tested(
        "architecture.ArchitectureTest",
        "textWithProhibitedDataIsRefusedAndNotStored",
        "createArchitectureVersion.elements[].name",
        "createArchitectureVersion.elements[].componentVersion",
        "createArchitectureVersion.trustBoundaries[].name",
        "confirmProfile.corrections");
    tested("evidence.StoredTextTest", "aFileNameIsKeptWithoutTheValue", "createUpload.fileName");
    tested(
        "evidence.CollectionTest",
        "anAddressOrNameWithProhibitedDataIsRefused",
        "createConnection.name",
        "createConnection.resource",
        "createConnection.baseUrl");
    tested(
        "evidence.SecurityTestPlanTest", "aBlockedTestNeverCountsAsDone", "setTestBlocked.reason");
    tested(
        "evidence.RemediationTest",
        "onlyValidPlansAreStored",
        "createRemediation.recommendation",
        "createRemediation.securityImpact",
        "createRemediation.affectedComponents[]");
    tested(
        "evidence.RemediationTest",
        "changesAndReportsAreCheckedLikeTheFirstPlan",
        "updateRemediation.recommendation",
        "updateRemediation.securityImpact",
        "updateRemediation.affectedComponents[]",
        "submitRemediationClosure.comment");
    tested(
        "evidence.EvidenceRequestTest",
        "changesNeedTheCurrentVersionAndAReasonWithoutForbiddenData",
        "updateEvidenceRequest.blockedReason");
    tested(
        "evidence.EvidencePlanTest",
        "aNameWithProhibitedDataIsRefusedAndNotStored",
        "assignEvidencePlanEntry.targetComponent");
    tested(
        "evidence.FieldworkTest",
        "prohibitedDataIsRefusedAndNotStored",
        "recordFieldwork.role",
        "recordFieldwork.summary",
        "withdrawFieldwork.reason");
    tested(
        "evidence.DraftsTest",
        "prohibitedDataIsRefusedAndNotStored",
        "createDraft.title",
        "createDraft.content");
    tested(
        "evidence.SharedEvidenceTest",
        "refusingNeedsAReasonAndNobodyDecidesAboutTheirOwn",
        "decideSharedEvidence.comment");
    tested(
        "evidence.SharedEvidenceTest",
        "withdrawnEvidenceNoLongerCounts",
        "withdrawSharedEvidence.reason");
    tested("evidence.SignOffTest", "notesReachTheOtherSideAndNothingElse", "addAssessorNote.text");
    tested(
        "identityaccess.stepup.EnrolmentTest",
        "aLabelWithProhibitedDataIsRefusedAndTheRegistrationStaysUsable",
        "registerWebAuthnCredential.label");
    tested(
        "agentrun.CustomerChatTest",
        "theChatIsStoredEncryptedAndWithoutCardData",
        "postChatMessage.text");
    tested(
        "admin.AdminOperationsTest",
        "nothingOperatorsTypeKeepsCardDataOrSecrets",
        "adminRegisterWebAuthnCredential.label",
        "adminDecideRequest.rationale",
        "adminRequestPackWithdrawal.reason",
        "adminRaisePackAdvisory.description",
        "adminProvisionTenant.name",
        "adminProvisionTenant.domainEvidence",
        "adminRequestIdpDomainsChange.domainEvidence",
        "adminRequestOperatorCredentialReset.reason",
        "adminRequestActivation.reason",
        "adminRecordAssessorVerification.evidenceNote",
        "adminRecordAssessorVerification.qualification",
        "adminWithdrawAssessorVerification.reason");

    notText("encrypted before it is stored and never returned", "createConnection.credential");
    notText("searched for, not stored", "searchEvidence.query", "searchKnowledge.query");
    tested(
        "evidence.SecurityTestPlanTest",
        "theReasonOfAnEmergencyStopLeavesNoChecksumOfACardNumber",
        "emergencyStopTenantTesting.reason");
    tested(
        "evidence.StoredTextTest",
        "namesOfThingsAreCheckedToo",
        "createStepUpChallenge.resourceType",
        "createStepUpChallenge.resourceId",
        "createUpload.contentType",
        "grantMembership.email");
    tested(
        "admin.AdminOperationsTest",
        "nothingOperatorsTypeKeepsCardDataOrSecrets",
        "adminCreateStepUpChallenge.resourceType",
        "adminCreateStepUpChallenge.resourceId",
        "adminRaisePackAdvisory.affectedRequirementIds[]",
        "adminProvisionTenant.verifiedDomains[]",
        "adminProvisionTenant.firstAdminEmail",
        "adminProvisionTenant.idp.idpKey",
        "adminProvisionTenant.idp.issuer",
        "adminRequestIdpDomainsChange.idpKey",
        "adminRequestIdpDomainsChange.verifiedDomains[]");
    notText(
        "one of the platform's own values, compared exactly",
        "createStepUpChallenge.action",
        "adminCreateStepUpChallenge.action",
        "grantMembership.roles[]",
        "proposeRequirementStatus.proposedValue",
        "saveCollectionPlan.capability");
    notText(
        "must name something that exists: a pack and what it defines, a test or a permitted target",
        "createAssessment.packIds[]",
        "addAssessorNote.requirementId",
        "createEvidenceRequest.alsoFor[].definitionId",
        "createEvidenceRequest.definitionId",
        "createUpload.requirementIds[]",
        "createDraft.requirementIds[]",
        "recordFieldwork.procedures[].procedureId",
        "recordFieldwork.procedures[].requirementId",
        "offerEvidence.definitionId",
        "recordCustomerFact.fact",
        "recordEvidenceFacts.definitionId",
        "startAgentRun.requirementId",
        "requestNewAssessmentVersion.migrateTo[].packId",
        "requestNewAssessmentVersion.migrateTo[].packVersion",
        "saveCollectionPlan.requirementIds[]",
        "createTestPlan.targets[]",
        "createTestPlan.tests[].profileId",
        "createTestPlan.tests[].testId",
        "updateTestPlan.targets[]",
        "updateTestPlan.tests[].profileId",
        "updateTestPlan.tests[].testId",
        "startOwnershipProof.target",
        "startSecurityTest.testId",
        "adminRequestPackInstall.packId",
        "adminRequestPackInstall.packVersion",
        "adminAssignPlan.planId",
        "adminRecordAssessorVerification.packId",
        "proposeScopeDecision.category");
  }

  @Test
  void everyTextFieldOfTheContractIsAccountedFor() {
    Set<String> known = new TreeSet<>(TESTED.keySet());
    known.addAll(NOT_TEXT.keySet());
    assertThat(known).hasSize(TESTED.size() + NOT_TEXT.size());
    assertThat(fields().stream().filter(f -> !NOT_BUILT.contains(operation(f))))
        .containsExactlyInAnyOrderElementsOf(known);
  }

  @Test
  void theNamedTestsExist() throws ClassNotFoundException {
    for (var entry : TESTED.entrySet()) {
      Class<?> test = Class.forName("com.psc.core." + entry.getValue()[0]);
      assertThat(
              Arrays.stream(test.getDeclaredMethods())
                  .filter(m -> m.isAnnotationPresent(Test.class))
                  .map(java.lang.reflect.Method::getName))
          .as(entry.getKey())
          .contains(entry.getValue()[1]);
    }
  }

  @Test
  void whatIsNotBuiltHasNoHandler() throws IOException {
    Pattern handler = Pattern.compile("@Authz\\(\"(" + String.join("|", NOT_BUILT) + ")\"\\)");
    try (var files = Files.walk(Path.of("src/main/java"))) {
      for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        assertThat(handler.matcher(Files.readString(file)).find()).as(file.toString()).isFalse();
      }
    }
  }

  /** The chat keeps the text without the value, and an emergency stop always stops. */
  @Test
  void theContractSaysThatATextCanBeRefused() {
    Set<String> silent = new TreeSet<>();
    OpenApiSchemas.root()
        .path("paths")
        .forEach(path ->
            path.forEach(op -> {
              String id = op.path("operationId").asString("");
              if (TESTED.keySet().stream().anyMatch(f -> operation(f).equals(id))
                  && !op.path("responses").has("422")) {
                silent.add(id);
              }
            }));
    assertThat(silent).isSubsetOf("emergencyStopTenantTesting", "postChatMessage");
  }

  private static String operation(String field) {
    return field.substring(0, field.indexOf('.'));
  }

  private static Set<String> fields() {
    Set<String> found = new TreeSet<>();
    OpenApiSchemas.root()
        .path("paths")
        .forEach(path ->
            path.properties().stream()
                .filter(op -> Set.of("post", "put", "patch", "delete").contains(op.getKey()))
                .forEach(op ->
                    resolved(op.getValue().path("requestBody"))
                        .path("content")
                        .forEach(c ->
                            collect(
                                c.path("schema"),
                                op.getValue().path("operationId").asString(),
                                0,
                                found))));
    return found;
  }

  /** Follows references, also into the files under schemas/. One that leads nowhere is an error. */
  private static JsonNode resolved(JsonNode node) {
    JsonNode current = node;
    while (current.has("$ref")) {
      String ref = current.path("$ref").asString();
      String file = ref.substring(0, ref.indexOf('#') < 0 ? ref.length() : ref.indexOf('#'));
      JsonNode root = file.isEmpty() ? OpenApiSchemas.root() : schemaFile(file);
      current = ref.contains("#/") ? root.at(ref.substring(ref.indexOf('#') + 1)) : root;
      assertThat(current.isMissingNode()).as(ref).isFalse();
    }
    return current;
  }

  /** A reference inside such a file would be read against the contract; none is in a request. */
  private static JsonNode schemaFile(String ref) {
    return JsonMapper.shared()
        .readTree(
            Path.of("../documentation/architecture/schemas")
                .resolve(Path.of(ref).getFileName())
                .toFile());
  }

  /** Forms without room for a card number. Any other pattern counts as a text. */
  private static final Set<String> SAFE_FORMS =
      Set.of("^[a-f0-9]{64}$", "^[0-9]{4}-[0-9]{2}$", "^[a-z]{2,8}$", "^[a-z]{1,4}-[0-9]{1,5}$");

  private static boolean canHoldACardNumber(JsonNode s) {
    return !SAFE_FORMS.contains(s.path("pattern").asString(""));
  }

  private static void collect(JsonNode schema, String path, int depth, Set<String> found) {
    JsonNode s = resolved(schema);
    if (depth > 6) {
      return;
    }
    Set<String> types =
        s.path("type").isArray()
            ? s.path("type").valueStream().map(JsonNode::asString).collect(Collectors.toSet())
            : Set.of(s.path("type").asString(""));
    if (types.contains("string")
        && !Set.of("uuid", "date", "date-time").contains(s.path("format").asString(""))
        && !s.has("enum")
        && !s.has("const")
        && canHoldACardNumber(s)) {
      found.add(path);
    }
    s.path("properties")
        .properties()
        .forEach(p -> collect(p.getValue(), path + "." + p.getKey(), depth + 1, found));
    if (s.has("items")) {
      collect(s.path("items"), path + "[]", depth + 1, found);
    }
    for (String many : new String[] {"oneOf", "anyOf", "allOf"}) {
      s.path(many).forEach(one -> collect(one, path, depth + 1, found));
    }
  }
}
