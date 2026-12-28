import { createContext, useContext } from "react";
import type { Schemas } from "./api/client";

export type Membership = Schemas["Membership"];

/**
 * Who may see which button. For convenience only: Core decides every request (ADR-0016) and refuses
 * what this list gets wrong. Mirrors Action.java.
 */
const ALLOWED = {
  createOrganization: ["org_admin"],
  createProduct: ["org_admin", "compliance_manager"],
  createEnvironment: ["org_admin", "compliance_manager", "product_owner", "security_manager"],
  createAssessment: ["org_admin", "compliance_manager", "product_owner", "security_manager"],
  createEvidenceRequest: ["org_admin", "compliance_manager"],
  updateEvidenceRequest: ["org_admin", "compliance_manager"],
  createUpload: [
    "org_admin",
    "compliance_manager",
    "security_manager",
    "product_owner",
    "evidence_contributor",
    "internal_assessor",
  ],
} as const;

export function may(membership: Membership, action: keyof typeof ALLOWED): boolean {
  const roles: readonly string[] = ALLOWED[action];
  return membership.roles.some((role) => roles.includes(role));
}

/** Whether a person with these roles can be asked for evidence; Core checks it, with their products. */
export function canOwnRequests(roles: readonly string[]): boolean {
  const owners: readonly string[] = ALLOWED.createUpload;
  return roles.some((role) => owners.includes(role));
}

export const SessionContext = createContext<Membership | undefined>(undefined);

export function useMembership(): Membership {
  const membership = useContext(SessionContext);
  if (membership === undefined) throw new Error("no session");
  return membership;
}
