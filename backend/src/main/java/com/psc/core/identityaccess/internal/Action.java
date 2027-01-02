package com.psc.core.identityaccess.internal;

import static com.psc.core.shared.security.Role.COMPLIANCE_MANAGER;
import static com.psc.core.shared.security.Role.EVIDENCE_CONTRIBUTOR;
import static com.psc.core.shared.security.Role.EXTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.INTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.ORG_ADMIN;
import static com.psc.core.shared.security.Role.PRODUCT_OWNER;
import static com.psc.core.shared.security.Role.READONLY_AUDITOR;
import static com.psc.core.shared.security.Role.SECURITY_MANAGER;

import com.psc.core.shared.security.OperatorRole;
import com.psc.core.shared.security.Role;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Permission matrix for the operations implemented so far (FR-IAM-02, OpenAPI {@code x-authz}).
 * Names equal the OpenAPI {@code x-authz.action}; contract tests check names and step-up flags.
 * Actions not listed here are denied.
 */
public enum Action {
  START_LOGIN("startLogin", Access.PUBLIC, Set.of(), false),
  COMPLETE_LOGIN("completeLogin", Access.PUBLIC, Set.of(), false),
  GET_CSRF_TOKEN("getCsrfToken", Access.SIGNED_IN, Set.of(), false),
  REFRESH_SESSION("refreshSession", Access.SIGNED_IN, Set.of(), false),
  LOGOUT("logout", Access.SIGNED_IN, Set.of(), false),
  // Entering a non-home tenant needs step-up; the controller enforces that case (ADR-0028).
  SWITCH_ACTIVE_MEMBERSHIP("switchActiveMembership", Access.SIGNED_IN, Set.of(), false),
  LIST_MY_MEMBERSHIPS("listMyMemberships", Access.SIGNED_IN, Set.of(), false),
  LIST_ORGANIZATIONS("listOrganizations", Access.ROLES, Roles.TENANT, false),
  CREATE_ORGANIZATION("createOrganization", Access.ROLES, Set.of(ORG_ADMIN), false),
  LIST_PRODUCTS("listProducts", Access.ROLES, Roles.TENANT, false),
  CREATE_PRODUCT("createProduct", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  LIST_ENVIRONMENTS("listEnvironments", Access.ROLES, Roles.TENANT, false),
  CREATE_ENVIRONMENT(
      "createEnvironment",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, PRODUCT_OWNER, SECURITY_MANAGER),
      false),
  LIST_TENANT_MEMBERSHIPS(
      "listTenantMemberships",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, READONLY_AUDITOR),
      false),
  GRANT_MEMBERSHIP("grantMembership", Access.ROLES, Set.of(ORG_ADMIN), true),
  REVOKE_MEMBERSHIP("revokeMembership", Access.ROLES, Set.of(ORG_ADMIN), true),
  LIST_AUDIT_EVENTS(
      "listAuditEvents",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, SECURITY_MANAGER, READONLY_AUDITOR),
      false),
  GET_USAGE("getUsage", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  GET_PLAN("getPlan", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  LIST_STATEMENTS("listStatements", Access.ROLES, Set.of(ORG_ADMIN), false),
  // Increment 1.2b: step-up, credentials, guests, recovery (ADR-0032).
  CREATE_STEP_UP_CHALLENGE("createStepUpChallenge", Access.SIGNED_IN, Set.of(), false),
  CREATE_WEBAUTHN_REGISTRATION_OPTIONS(
      "createWebAuthnRegistrationOptions", Access.SIGNED_IN, Set.of(), false),
  // Needs step-up when the user already has an active credential (enforced in the handler).
  REGISTER_WEBAUTHN_CREDENTIAL("registerWebAuthnCredential", Access.SIGNED_IN, Set.of(), false),
  LIST_MY_WEBAUTHN_CREDENTIALS("listMyWebAuthnCredentials", Access.SIGNED_IN, Set.of(), false),
  REVOKE_WEBAUTHN_CREDENTIAL("revokeWebAuthnCredential", Access.SIGNED_IN, Set.of(), true),
  LIST_MY_INVITATIONS("listMyInvitations", Access.SIGNED_IN, Set.of(), false),
  ACCEPT_INVITATION("acceptInvitation", Access.SIGNED_IN, Set.of(), true),
  REQUEST_STEP_UP_RECOVERY("requestStepUpRecovery", Access.SIGNED_IN, Set.of(), false),
  LIST_STEP_UP_RECOVERY_REQUESTS(
      "listStepUpRecoveryRequests", Access.ROLES, Set.of(ORG_ADMIN), false),
  DECIDE_STEP_UP_RECOVERY("decideStepUpRecovery", Access.ROLES, Set.of(ORG_ADMIN), true),
  CANCEL_INVITATION("cancelInvitation", Access.ROLES, Set.of(ORG_ADMIN), false),
  LIST_INVITATIONS("listInvitations", Access.ROLES, Set.of(ORG_ADMIN), false),
  // Milestone M5: everybody's own notices.
  LIST_NOTIFICATIONS("listNotifications", Access.ROLES, Roles.TENANT, false),
  COUNT_UNREAD_NOTIFICATIONS("countUnreadNotifications", Access.ROLES, Roles.TENANT, false),
  MARK_NOTIFICATION_READ("markNotificationRead", Access.ROLES, Roles.TENANT, false),
  MARK_ALL_NOTIFICATIONS_READ("markAllNotificationsRead", Access.ROLES, Roles.TENANT, false),
  GET_NOTIFICATION_PREFERENCES("getNotificationPreferences", Access.ROLES, Roles.TENANT, false),
  UPDATE_NOTIFICATION_PREFERENCES(
      "updateNotificationPreferences", Access.ROLES, Roles.TENANT, false),
  // Increment 1.4: packs the tenant is entitled to (FR-PACK-05).
  LIST_ENTITLED_PACKS("listEntitledPacks", Access.ROLES, Roles.TENANT, false),
  // Increment 1.3: assessments, guarded transitions, scope decisions, reviews (ADR-0025 am. 1).
  LIST_ASSESSMENTS("listAssessments", Access.ROLES, Roles.TENANT, false),
  CREATE_ASSESSMENT(
      "createAssessment",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, PRODUCT_OWNER, SECURITY_MANAGER),
      false),
  GET_ASSESSMENT("getAssessment", Access.ROLES, Roles.TENANT, false),
  GET_ASSESSMENT_VERSION("getAssessmentVersion", Access.ROLES, Roles.TENANT, false),
  REQUEST_NEW_ASSESSMENT_VERSION(
      "requestNewAssessmentVersion",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, PRODUCT_OWNER, SECURITY_MANAGER),
      false),
  GET_COVERAGE("getCoverage", Access.ROLES, Roles.TENANT, false),
  GET_ASSESSMENT_PROGRESS("getAssessmentProgress", Access.ROLES, Roles.TENANT, false),
  GET_REQUIREMENT("getRequirement", Access.ROLES, Roles.TENANT, false),
  LIST_REQUIREMENT_STATUSES("listRequirementStatuses", Access.ROLES, Roles.TENANT, false),
  PROPOSE_REQUIREMENT_STATUS(
      "proposeRequirementStatus",
      Access.ROLES,
      Set.of(
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      false),
  // Who may accept is further limited by SoD (G15) in the transition service.
  ACCEPT_REQUIREMENT_CONCLUSION(
      "acceptRequirementConclusion",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
      true),
  REQUEST_COMPLETION(
      "requestCompletion", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), true),
  TRANSITION_ASSESSMENT_LIFECYCLE(
      "transitionAssessmentLifecycle",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, INTERNAL_ASSESSOR),
      false),
  LIST_SCOPE_DECISIONS("listScopeDecisions", Access.ROLES, Roles.TENANT, false),
  LIST_SCOPE_CATEGORIES("listScopeCategories", Access.ROLES, Roles.TENANT, false),
  GET_ASSESSMENT_PROFILE("getAssessmentProfile", Access.ROLES, Roles.EVIDENCE_READERS, false),
  UPDATE_ASSESSMENT_PROFILE(
      "updateAssessmentProfile", Access.ROLES, Set.of(COMPLIANCE_MANAGER, PRODUCT_OWNER), false),
  ADD_SCOPE_EVIDENCE(
      "addScopeEvidence",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER, INTERNAL_ASSESSOR),
      false),
  PROPOSE_SCOPE_DECISION(
      "proposeScopeDecision",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER, INTERNAL_ASSESSOR),
      false),
  LIST_MY_REVIEW_TASKS("listMyReviewTasks", Access.ROLES, Roles.TENANT, false),
  // Shows who asked, so only the roles that decide reviews (M2 decision 3).
  GET_REVIEW(
      "getReview",
      Access.ROLES,
      Set.of(
          ORG_ADMIN,
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      false),
  // Eligibility per review kind and SoD are checked by the review module.
  ASSIGN_REVIEW_TASK(
      "assignReviewTask",
      Access.ROLES,
      Set.of(
          ORG_ADMIN,
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      false),
  DECIDE_REVIEW(
      "decideReview",
      Access.ROLES,
      Set.of(
          ORG_ADMIN,
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      true),
  // Increment 1.5b: evidence uploads and records (ADR-0010 amendment 2).
  CREATE_UPLOAD(
      "createUpload",
      Access.ROLES,
      Set.of(
          ORG_ADMIN,
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          EVIDENCE_CONTRIBUTOR,
          INTERNAL_ASSESSOR),
      false),
  LIST_EVIDENCE_DEFINITIONS("listEvidenceDefinitions", Access.ROLES, Roles.TENANT, false),
  LIST_EVIDENCE_REQUESTS("listEvidenceRequests", Access.ROLES, Roles.TENANT, false),
  LIST_EVIDENCE_REQUEST_OWNERS(
      "listEvidenceRequestOwners", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  CREATE_EVIDENCE_REQUEST(
      "createEvidenceRequest", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  UPDATE_EVIDENCE_REQUEST(
      "updateEvidenceRequest", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  // The plan says what is needed for each testing procedure; people add who and which component,
  // namely those who ask for evidence and so know who can deliver it.
  LIST_EVIDENCE_PLAN("listEvidencePlan", Access.ROLES, Roles.TENANT, false),
  ASSIGN_EVIDENCE_PLAN_ENTRY(
      "assignEvidencePlanEntry", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  // Milestone P2: an interview or observation is the assessors' record, as a note of that kind is.
  // The same rule as for notes: a qualification for the standard is checked at the sign-off.
  LIST_FIELDWORK("listFieldwork", Access.ROLES, Roles.RESULT_READERS, false),
  RECORD_FIELDWORK(
      "recordFieldwork", Access.ROLES, Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR), false),
  WITHDRAW_FIELDWORK(
      "withdrawFieldwork", Access.ROLES, Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR), false),
  // Drafts are written by the customer and read by whoever may open evidence (FR-EVP-05). Not by
  // members limited to single assessments: a draft describes the whole environment, as its outline.
  LIST_DRAFTS("listDrafts", Access.ROLES, Roles.EVIDENCE_READERS, false),
  CREATE_DRAFT(
      "createDraft",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, PRODUCT_OWNER, SECURITY_MANAGER),
      false),
  GET_DRAFT("getDraft", Access.ROLES, Roles.EVIDENCE_READERS, false),
  GET_DRAFT_FILE("getDraftFile", Access.ROLES, Roles.EVIDENCE_READERS, false),
  GET_DRAFT_OUTLINE("getDraftOutline", Access.ROLES, Roles.EVIDENCE_READERS, false),
  LIST_UPLOADS("listUploads", Access.ROLES, Roles.TENANT, false),
  GET_UPLOAD_STATUS("getUploadStatus", Access.ROLES, Roles.TENANT, false),
  GET_EVIDENCE_RECORD("getEvidenceRecord", Access.ROLES, Roles.TENANT, false),
  LIST_EVIDENCE_VERSIONS("listEvidenceVersions", Access.ROLES, Roles.TENANT, false),
  // M2: reading cleaned evidence, and answering what it shows (ADR-0025 amendment 2).
  GET_EVIDENCE_CONTENT("getEvidenceContent", Access.ROLES, Roles.EVIDENCE_READERS, false),
  SEARCH_EVIDENCE("searchEvidence", Access.ROLES, Roles.EVIDENCE_READERS, false),
  SEARCH_KNOWLEDGE("searchKnowledge", Access.ROLES, Roles.TENANT, false),
  LIST_REQUIREMENT_EVIDENCE("listRequirementEvidence", Access.ROLES, Roles.EVIDENCE_READERS, false),
  LIST_COLLECTED_ANSWERS("listCollectedAnswers", Access.ROLES, Roles.EVIDENCE_READERS, false),
  GET_SCAN_RESULTS("getScanResults", Access.ROLES, Roles.EVIDENCE_READERS, false),
  RECORD_EVIDENCE_FACTS(
      "recordEvidenceFacts", Access.ROLES, Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR), false),
  // M9: linked assessments and evidence offered to another standard (ADR-0035). Who decides
  // neither offered nor contributed the evidence; the evidence module and V39 check that.
  LIST_LINKED_ASSESSMENTS("listLinkedAssessments", Access.ROLES, Roles.RESULT_READERS, false),
  LINK_ASSESSMENTS("linkAssessments", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  UNLINK_ASSESSMENTS(
      "unlinkAssessments", Access.ROLES, Set.of(ORG_ADMIN, COMPLIANCE_MANAGER), false),
  LIST_LOOK_AGAIN("listLookAgain", Access.ROLES, Roles.RESULT_READERS, false),
  LIST_SHARED_EVIDENCE("listSharedEvidence", Access.ROLES, Roles.EVIDENCE_READERS, false),
  OFFER_EVIDENCE(
      "offerEvidence",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, INTERNAL_ASSESSOR),
      false),
  DECIDE_SHARED_EVIDENCE(
      "decideSharedEvidence", Access.ROLES, Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR), false),
  WITHDRAW_SHARED_EVIDENCE(
      "withdrawSharedEvidence", Access.ROLES, Set.of(COMPLIANCE_MANAGER, INTERNAL_ASSESSOR), false),
  // M3: gaps and the measures that fix them (ADR-0025 amendment 3). Whoever is responsible for a
  // measure sees and reports it; the findings module checks that.
  LIST_FINDINGS("listFindings", Access.ROLES, Roles.RESULT_READERS, false),
  LIST_REMEDIATIONS("listRemediations", Access.ROLES, Roles.TENANT, false),
  GET_REMEDIATION("getRemediation", Access.ROLES, Roles.TENANT, false),
  LIST_REMEDIATION_OWNERS(
      "listRemediationOwners",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER),
      false),
  CREATE_REMEDIATION(
      "createRemediation",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER),
      false),
  UPDATE_REMEDIATION(
      "updateRemediation",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER),
      false),
  SUBMIT_REMEDIATION_CLOSURE(
      "submitRemediationClosure",
      Access.ROLES,
      Set.of(
          ORG_ADMIN,
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          EVIDENCE_CONTRIBUTOR,
          INTERNAL_ASSESSOR),
      false),
  // M6: connections (ADR-0023 amendment 2). A credential for a customer's system is entered and
  // removed with a passkey; what is read through it can be planned by whoever may add evidence.
  LIST_CONNECTION_PROVIDERS(
      "listConnectionProviders", Access.ROLES, Roles.CONNECTION_READERS, false),
  LIST_CONNECTIONS("listConnections", Access.ROLES, Roles.CONNECTION_READERS, false),
  CREATE_CONNECTION("createConnection", Access.ROLES, Set.of(ORG_ADMIN, SECURITY_MANAGER), true),
  DELETE_CONNECTION("deleteConnection", Access.ROLES, Set.of(ORG_ADMIN, SECURITY_MANAGER), true),
  SET_CONNECTION_PAUSED(
      "setConnectionPaused", Access.ROLES, Set.of(ORG_ADMIN, SECURITY_MANAGER), false),
  VERIFY_CONNECTION("verifyConnection", Access.ROLES, Set.of(ORG_ADMIN, SECURITY_MANAGER), false),
  LIST_COLLECTION_PLANS("listCollectionPlans", Access.ROLES, Roles.CONNECTION_READERS, false),
  SAVE_COLLECTION_PLAN("saveCollectionPlan", Access.ROLES, Roles.COLLECTORS, false),
  DELETE_COLLECTION_PLAN("deleteCollectionPlan", Access.ROLES, Roles.COLLECTORS, false),
  START_COLLECTION("startCollection", Access.ROLES, Roles.COLLECTORS, false),
  LIST_COLLECTION_JOBS("listCollectionJobs", Access.ROLES, Roles.CONNECTION_READERS, false),
  // M7: security tests (ADR-0022). Starting takes a signature and a second person; stopping takes
  // neither. The decision about a signed plan is decideReview.
  DESIGNATE_TESTING_SIGNATORY("designateTestingSignatory", Access.ROLES, Set.of(ORG_ADMIN), true),
  LIST_REQUIRED_TESTS("listRequiredTests", Access.ROLES, Roles.TEST_READERS, false),
  SET_TEST_BLOCKED("setTestBlocked", Access.ROLES, Roles.TEST_PLANNERS, false),
  LIST_TEST_PLANS("listTestPlans", Access.ROLES, Roles.TEST_READERS, false),
  GET_TEST_PLAN("getTestPlan", Access.ROLES, Roles.TEST_READERS, false),
  CREATE_TEST_PLAN("createTestPlan", Access.ROLES, Roles.TEST_PLANNERS, false),
  UPDATE_TEST_PLAN("updateTestPlan", Access.ROLES, Roles.TEST_PLANNERS, false),
  START_OWNERSHIP_PROOF("startOwnershipProof", Access.ROLES, Roles.TEST_PLANNERS, false),
  VERIFY_OWNERSHIP_PROOF("verifyOwnershipProof", Access.ROLES, Roles.TEST_PLANNERS, false),
  SIGN_TEST_AUTHORIZATION(
      "signTestAuthorization", Access.ROLES, Set.of(ORG_ADMIN, SECURITY_MANAGER), true),
  REVOKE_TEST_AUTHORIZATION("revokeTestAuthorization", Access.ROLES, Roles.TEST_STOPPERS, false),
  LIST_TEST_JOBS("listTestJobs", Access.ROLES, Roles.TEST_READERS, false),
  START_SECURITY_TEST("startSecurityTest", Access.ROLES, Roles.TEST_PLANNERS, false),
  CANCEL_TEST_JOB("cancelTestJob", Access.ROLES, Roles.TEST_STOPPERS, false),
  EMERGENCY_STOP_TENANT_TESTING(
      "emergencyStopTenantTesting",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, SECURITY_MANAGER),
      false),
  // M3: reports, a fixed copy of the results (ADR-0023 amendment 1).
  GENERATE_REPORT(
      "generateReport",
      Access.ROLES,
      Set.of(
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      false),
  LIST_REPORTS("listReports", Access.ROLES, Roles.RESULT_READERS, false),
  GET_REPORT("getReport", Access.ROLES, Roles.RESULT_READERS, false),
  GET_REPORT_CONTENT("getReportContent", Access.ROLES, Roles.RESULT_READERS, false),
  REQUEST_REPORT_APPROVAL(
      "requestReportApproval",
      Access.ROLES,
      Set.of(
          COMPLIANCE_MANAGER,
          SECURITY_MANAGER,
          PRODUCT_OWNER,
          INTERNAL_ASSESSOR,
          EXTERNAL_ASSESSOR),
      false),
  // M9: outside assessors (ADR-0025 amendment). Whether somebody is qualified, independent and had
  // no part in the evidence is checked by the assessors module and by V40.
  GET_ASSESSOR_STANDING("getAssessorStanding", Access.ROLES, Set.of(EXTERNAL_ASSESSOR), false),
  DECLARE_INDEPENDENCE("declareIndependence", Access.ROLES, Set.of(EXTERNAL_ASSESSOR), false),
  SIGN_OFF_REPORT("signOffReport", Access.ROLES, Set.of(EXTERNAL_ASSESSOR), true),
  LIST_ASSESSOR_NOTES("listAssessorNotes", Access.ROLES, Roles.RESULT_READERS, false),
  ADD_ASSESSOR_NOTE(
      "addAssessorNote",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
      false),
  // Increment 1.6a: agent runs. Running AI work proposes statuses and scope, so the roles that
  // may propose start and resume runs; stopping needs no step-up (ADR-0028 §5).
  START_AGENT_RUN(
      "startAgentRun",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER, INTERNAL_ASSESSOR),
      false),
  // P3: whoever has Core lead an assessment needs every right Core then uses (PersonInAbsence).
  GET_AI_LEAD("getAiLead", Access.ROLES, Roles.RESULT_READERS, false),
  SET_AI_LEAD("setAiLead", Access.ROLES, Set.of(COMPLIANCE_MANAGER), false),
  GET_AGENT_RUN("getAgentRun", Access.ROLES, Roles.TENANT, false),
  // M4: what the AI suggested (ADR-0018 amendment). Whoever may take over a suggestion may also
  // set it aside; the agent-run module checks that per kind.
  GET_AI_STATUS("getAiStatus", Access.SIGNED_IN, Set.of(), false),
  LIST_AGENT_RUNS("listAgentRuns", Access.ROLES, Roles.RESULT_READERS, false),
  // M4 part 2: the chat, and what people declare about their environment.
  LIST_CHAT_MESSAGES("listChatMessages", Access.ROLES, Roles.EVIDENCE_READERS, false),
  POST_CHAT_MESSAGE("postChatMessage", Access.ROLES, Roles.FACT_GIVERS, false),
  LIST_CUSTOMER_FACTS("listCustomerFacts", Access.ROLES, Roles.EVIDENCE_READERS, false),
  RECORD_CUSTOMER_FACT("recordCustomerFact", Access.ROLES, Roles.FACT_GIVERS, false),
  // Milestone P1: the model of the environment. Who confirms it also answers for the profile.
  LIST_ARCHITECTURE_VERSIONS(
      "listArchitectureVersions", Access.ROLES, Roles.EVIDENCE_READERS, false),
  CREATE_ARCHITECTURE_VERSION("createArchitectureVersion", Access.ROLES, Roles.FACT_GIVERS, false),
  GET_ARCHITECTURE_VERSION("getArchitectureVersion", Access.ROLES, Roles.EVIDENCE_READERS, false),
  CONFIRM_PROFILE("confirmProfile", Access.ROLES, Set.of(COMPLIANCE_MANAGER, PRODUCT_OWNER), false),
  DIFF_ARCHITECTURE_VERSIONS(
      "diffArchitectureVersions", Access.ROLES, Roles.EVIDENCE_READERS, false),
  LIST_AI_RESULTS("listAiResults", Access.ROLES, Roles.EVIDENCE_READERS, false),
  REJECT_AI_SUGGESTION("rejectAiSuggestion", Access.ROLES, Roles.EVIDENCE_READERS, false),
  RESUME_AGENT_RUN(
      "resumeAgentRun",
      Access.ROLES,
      Set.of(COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER, INTERNAL_ASSESSOR),
      false),
  CANCEL_AGENT_RUN(
      "cancelAgentRun",
      Access.ROLES,
      Set.of(ORG_ADMIN, COMPLIANCE_MANAGER, SECURITY_MANAGER, PRODUCT_OWNER, INTERNAL_ASSESSOR),
      false),
  // Increment 1.3c: admin listener, platform operators only (ADR-0034).
  ADMIN_START_LOGIN("adminStartLogin"),
  ADMIN_COMPLETE_LOGIN("adminCompleteLogin"),
  ADMIN_GET_CSRF_TOKEN("adminGetCsrfToken", Operators.ANY, false),
  ADMIN_LOGOUT("adminLogout", Operators.ANY, false),
  ADMIN_WHO_AM_I("adminWhoAmI", Operators.ANY, false),
  ADMIN_CREATE_STEP_UP_CHALLENGE("adminCreateStepUpChallenge", Operators.ANY, false),
  ADMIN_CREATE_WEBAUTHN_REGISTRATION_OPTIONS(
      "adminCreateWebAuthnRegistrationOptions", Operators.ANY, false),
  // Needs step-up when the operator already has an active key (enforced in the handler).
  ADMIN_REGISTER_WEBAUTHN_CREDENTIAL("adminRegisterWebAuthnCredential", Operators.ANY, false),
  ADMIN_LIST_REQUESTS("adminListRequests", Operators.ANY, false),
  // The role needed to decide depends on the request kind (checked by the admin module).
  ADMIN_DECIDE_REQUEST("adminDecideRequest", Operators.ANY, true),
  ADMIN_REQUEST_PACK_INSTALL("adminRequestPackInstall", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_REQUEST_PACK_WITHDRAWAL(
      "adminRequestPackWithdrawal", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_RAISE_PACK_ADVISORY("adminRaisePackAdvisory", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_ENTITLE_PACK("adminEntitlePack", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_REVOKE_PACK_ENTITLEMENT(
      "adminRevokePackEntitlement", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_SYNC_SOURCE_REGISTER("adminSyncSourceRegister", Set.of(OperatorRole.PACK_OPERATOR), true),
  ADMIN_PROVISION_TENANT("adminProvisionTenant", Set.of(OperatorRole.TENANT_OPERATOR), true),
  ADMIN_REQUEST_IDP_DOMAINS_CHANGE(
      "adminRequestIdpDomainsChange", Set.of(OperatorRole.TENANT_OPERATOR), true),
  ADMIN_RECORD_ASSESSOR_VERIFICATION(
      "adminRecordAssessorVerification", Set.of(OperatorRole.TENANT_OPERATOR), true),
  ADMIN_WITHDRAW_ASSESSOR_VERIFICATION(
      "adminWithdrawAssessorVerification", Set.of(OperatorRole.TENANT_OPERATOR), true),
  ADMIN_LIST_ASSESSOR_VERIFICATIONS(
      "adminListAssessorVerifications", Set.of(OperatorRole.TENANT_OPERATOR), false),
  ADMIN_LIST_PLANS("adminListPlans", Set.of(OperatorRole.TENANT_OPERATOR), false),
  ADMIN_ASSIGN_PLAN("adminAssignPlan", Set.of(OperatorRole.TENANT_OPERATOR), true),
  ADMIN_REQUEST_OPERATOR_CREDENTIAL_RESET(
      "adminRequestOperatorCredentialReset", Set.of(OperatorRole.PLATFORM_ADMIN), true),
  // A pending operator asks to be activated; a different active platform_admin decides (H1).
  ADMIN_REQUEST_ACTIVATION("adminRequestActivation", Operators.ANY, true);

  /**
   * Actions a pending (not yet activated) operator may use: session housekeeping, key enrolment and
   * the activation request (review 1.3c H1).
   */
  private static final Set<String> WHILE_PENDING =
      Set.of(
          "adminGetCsrfToken",
          "adminLogout",
          "adminWhoAmI",
          "adminCreateStepUpChallenge",
          "adminCreateWebAuthnRegistrationOptions",
          "adminRegisterWebAuthnCredential",
          "adminRequestActivation");

  /**
   * The only actions for somebody limited to single assessments (ADR-0009 amendment). Each checks
   * the assessment itself, not only its product; whatever is not here is refused for them.
   */
  private static final Set<String> FOR_SINGLE_ASSESSMENTS =
      Set.of(
          "listOrganizations",
          "listNotifications",
          "countUnreadNotifications",
          "markNotificationRead",
          "markAllNotificationsRead",
          "getNotificationPreferences",
          "updateNotificationPreferences",
          "listAssessments",
          "getAssessment",
          "getAssessmentVersion",
          "getCoverage",
          "getAssessmentProgress",
          "getRequirement",
          "listRequirementStatuses",
          "proposeRequirementStatus",
          "acceptRequirementConclusion",
          "listScopeDecisions",
          "listScopeCategories",
          "getAssessmentProfile",
          "listMyReviewTasks",
          "getReview",
          "assignReviewTask",
          "decideReview",
          "listEvidenceDefinitions",
          "listEvidenceRequests",
          "getEvidenceRecord",
          "listEvidenceVersions",
          "getEvidenceContent",
          "searchEvidence",
          "searchKnowledge",
          "listRequirementEvidence",
          "listCollectedAnswers",
          "getScanResults",
          "recordEvidenceFacts",
          "listLookAgain",
          "listSharedEvidence",
          "decideSharedEvidence",
          "listFindings",
          "listRemediations",
          "getRemediation",
          "generateReport",
          "listReports",
          "getReport",
          "getReportContent",
          "requestReportApproval",
          "listAiResults",
          "rejectAiSuggestion",
          "listCustomerFacts",
          "getAssessorStanding",
          "declareIndependence",
          "listAssessorNotes",
          "addAssessorNote",
          "listFieldwork",
          "recordFieldwork",
          "withdrawFieldwork",
          "signOffReport");

  /** True for the actions somebody limited to single assessments may use. */
  public boolean forSingleAssessments() {
    return access != Access.ROLES || FOR_SINGLE_ASSESSMENTS.contains(operation);
  }

  /** True for the admin actions a pending operator may use. */
  public boolean allowedWhilePending() {
    return WHILE_PENDING.contains(operation);
  }

  /** Who may call an action. */
  public enum Access {
    PUBLIC,
    SIGNED_IN,
    ROLES,
    /** A platform operator on the admin listener holding one of {@link #operatorRoles()}. */
    OPERATOR
  }

  private static final class Operators {
    static final Set<OperatorRole> ANY = EnumSet.allOf(OperatorRole.class);
  }

  private static final class Roles {
    /** Customer-tenant roles; platform administrators and support staff use the admin listener. */
    static final Set<Role> TENANT =
        EnumSet.complementOf(EnumSet.of(Role.PLATFORM_ADMIN, Role.SUPPORT_ENGINEER));

    /** Who may open evidence; administrators and contributors may not. */
    static final Set<Role> EVIDENCE_READERS =
        EnumSet.of(
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.INTERNAL_ASSESSOR,
            Role.EXTERNAL_ASSESSOR);

    /** Who may have evidence collected (also {@code connections.internal.CollectionSteps}). */
    static final Set<Role> COLLECTORS =
        EnumSet.of(
            Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.PRODUCT_OWNER);

    static final Set<Role> CONNECTION_READERS =
        EnumSet.of(
            Role.ORG_ADMIN,
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.INTERNAL_ASSESSOR,
            Role.EXTERNAL_ASSESSOR,
            Role.READONLY_AUDITOR);

    static final Set<Role> TEST_READERS =
        EnumSet.of(
            Role.ORG_ADMIN,
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.SECURITY_TESTER,
            Role.INTERNAL_ASSESSOR,
            Role.EXTERNAL_ASSESSOR,
            Role.READONLY_AUDITOR);

    static final Set<Role> TEST_PLANNERS =
        EnumSet.of(Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.SECURITY_TESTER);

    /** Everybody who sees the tests of their own company; guests and auditors only read. */
    static final Set<Role> TEST_STOPPERS =
        EnumSet.of(
            Role.ORG_ADMIN,
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.SECURITY_TESTER,
            Role.INTERNAL_ASSESSOR);

    /** Who speaks for the customer about its environment. */
    static final Set<Role> FACT_GIVERS =
        EnumSet.of(
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.INTERNAL_ASSESSOR);

    /** Who reads results as a whole: gaps, measures and reports. */
    static final Set<Role> RESULT_READERS =
        EnumSet.of(
            Role.COMPLIANCE_MANAGER,
            Role.SECURITY_MANAGER,
            Role.PRODUCT_OWNER,
            Role.INTERNAL_ASSESSOR,
            Role.EXTERNAL_ASSESSOR,
            Role.READONLY_AUDITOR);
  }

  private final String operation;
  private final Access access;
  private final Set<Role> roles;
  private final boolean stepUp;
  private final Set<OperatorRole> operatorRoles;
  private final boolean admin;

  /** Customer-listener action. */
  Action(String operation, Access access, Set<Role> roles, boolean stepUp) {
    this.operation = operation;
    this.access = access;
    this.roles = Set.copyOf(roles);
    this.stepUp = stepUp;
    this.operatorRoles = Set.of();
    this.admin = false;
  }

  /** Admin-listener action for operators holding one of {@code operatorRoles}. */
  Action(String operation, Set<OperatorRole> operatorRoles, boolean stepUp) {
    this.operation = operation;
    this.access = Access.OPERATOR;
    this.roles = Set.of();
    this.stepUp = stepUp;
    this.operatorRoles = Set.copyOf(operatorRoles);
    this.admin = true;
  }

  /** Public admin-listener action (workforce sign-in). */
  Action(String operation) {
    this.operation = operation;
    this.access = Access.PUBLIC;
    this.roles = Set.of();
    this.stepUp = false;
    this.operatorRoles = Set.of();
    this.admin = true;
  }

  public Set<OperatorRole> operatorRoles() {
    return operatorRoles;
  }

  /** True for actions served only on the admin listener (ADR-0034 §1). */
  public boolean admin() {
    return admin;
  }

  public String operation() {
    return operation;
  }

  public Access access() {
    return access;
  }

  public Set<Role> roles() {
    return roles;
  }

  public boolean stepUp() {
    return stepUp;
  }

  public static Optional<Action> byOperation(String operation) {
    for (Action action : values()) {
      if (action.operation.equals(operation)) {
        return Optional.of(action);
      }
    }
    return Optional.empty();
  }
}
