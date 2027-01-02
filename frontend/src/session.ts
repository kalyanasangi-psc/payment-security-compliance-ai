import { createContext, useContext } from "react";
import type { Schemas } from "./api/client";

export type Membership = Schemas["Membership"];

/**
 * Who may see which button. For convenience only: Core decides every request (ADR-0016) and refuses
 * what this list gets wrong. Mirrors Action.java.
 */
const ALLOWED = {
  listTenantMemberships: ["org_admin", "compliance_manager", "readonly_auditor"],
  grantMembership: ["org_admin"],
  getUsage: ["org_admin", "compliance_manager"],
  getPlan: ["org_admin", "compliance_manager"],
  listStatements: ["org_admin"],
  listAssessorNotes: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  addAssessorNote: ["compliance_manager", "internal_assessor", "external_assessor"],
  listLookAgain: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  listConnections: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  createConnection: ["org_admin", "security_manager"],
  listRequiredTests: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "security_tester",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  signTestAuthorization: ["org_admin", "security_manager"],
  emergencyStopTenantTesting: ["org_admin", "compliance_manager", "security_manager"],
  startCollection: ["org_admin", "compliance_manager", "security_manager", "product_owner"],
  listInvitations: ["org_admin"],
  listStepUpRecoveryRequests: ["org_admin"],
  listAuditEvents: ["org_admin", "compliance_manager", "security_manager", "readonly_auditor"],
  createOrganization: ["org_admin"],
  createProduct: ["org_admin", "compliance_manager"],
  createEnvironment: ["org_admin", "compliance_manager", "product_owner", "security_manager"],
  createAssessment: ["org_admin", "compliance_manager", "product_owner", "security_manager"],
  createEvidenceRequest: ["org_admin", "compliance_manager"],
  assignEvidencePlanEntry: ["org_admin", "compliance_manager"],
  listFieldwork: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  recordFieldwork: ["internal_assessor", "external_assessor"],
  withdrawFieldwork: ["internal_assessor", "external_assessor"],
  listDrafts: ["compliance_manager", "security_manager", "product_owner", "internal_assessor", "external_assessor"],
  getDraftOutline: ["compliance_manager", "security_manager", "product_owner", "internal_assessor", "external_assessor"],
  createDraft: ["compliance_manager", "product_owner", "security_manager"],
  updateEvidenceRequest: ["org_admin", "compliance_manager"],
  transitionAssessmentLifecycle: ["org_admin", "compliance_manager", "internal_assessor"],
  requestCompletion: ["org_admin", "compliance_manager"],
  listArchitectureVersions: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  createArchitectureVersion: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  confirmProfile: ["compliance_manager", "product_owner"],
  getAssessmentProfile: ["compliance_manager", "security_manager", "product_owner", "internal_assessor", "external_assessor"],
  updateAssessmentProfile: ["compliance_manager", "product_owner"],
  addScopeEvidence: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  proposeScopeDecision: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  proposeRequirementStatus: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  acceptRequirementConclusion: ["compliance_manager", "internal_assessor", "external_assessor"],
  requestNewAssessmentVersion: ["org_admin", "compliance_manager", "product_owner", "security_manager"],
  searchEvidence: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  getEvidenceContent: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  listFindings: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  recordEvidenceFacts: ["internal_assessor", "external_assessor"],
  listCustomerFacts: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  recordCustomerFact: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  postChatMessage: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  startAgentRun: ["compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  cancelAgentRun: ["org_admin", "compliance_manager", "security_manager", "product_owner", "internal_assessor"],
  listAgentRuns: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  getAiLead: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  setAiLead: ["compliance_manager"],
  startSecurityTest: ["compliance_manager", "security_manager", "security_tester"],
  decideReview: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  listLinkedAssessments: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
    "readonly_auditor",
  ],
  linkAssessments: ["org_admin", "compliance_manager"],
  listSharedEvidence: [
    "compliance_manager",
    "security_manager",
    "product_owner",
    "internal_assessor",
    "external_assessor",
  ],
  offerEvidence: ["compliance_manager", "security_manager", "internal_assessor"],
  decideSharedEvidence: ["internal_assessor", "external_assessor"],
  withdrawSharedEvidence: ["compliance_manager", "internal_assessor"],
  createUpload: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "evidence_contributor",
    "internal_assessor",
  ],
} as const;

export type Allowed = keyof typeof ALLOWED;

/** Who can do it, to tell somebody who cannot. */
export const rolesFor = (action: Allowed): readonly string[] => ALLOWED[action];

/** What an outside assessor with access to single assessments may use of the list above. */
const FOR_SINGLE_ASSESSMENTS: readonly Allowed[] = [
  "listAssessorNotes",
  "addAssessorNote",
  "listFieldwork",
  "recordFieldwork",
  "withdrawFieldwork",
  "listLookAgain",
  "proposeRequirementStatus",
  "acceptRequirementConclusion",
  "searchEvidence",
  "getAssessmentProfile",
  "getEvidenceContent",
  "listFindings",
  "recordEvidenceFacts",
  "listCustomerFacts",
  "decideReview",
  "listSharedEvidence",
  "decideSharedEvidence",
];

export function may(membership: Membership, action: Allowed): boolean {
  if (membership.singleAssessments && !FOR_SINGLE_ASSESSMENTS.includes(action)) return false;
  const roles: readonly string[] = ALLOWED[action];
  return membership.roles.some((role) => roles.includes(role));
}

export const SessionContext = createContext<Membership | undefined>(undefined);

export function useMembership(): Membership {
  const membership = useContext(SessionContext);
  if (membership === undefined) throw new Error("no session");
  return membership;
}
