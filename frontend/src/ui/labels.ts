/** Codes of the API as readable text. An unknown code (a newer Core) is shown as it is. */
const NAMES: Record<string, string> = {
  org_admin: "Administrator",
  readonly_auditor: "Read-only auditor",
  lab_reviewer: "Laboratory reviewer",
  pan: "Card number",
  cvv: "Card verification code",
  T0_ai_generated_draft: "Draft written by AI",
  approved_readiness: "Internal review completed",
  cde: "Cardholder data environment",
  connected_to: "Connected to it",
  security_impacting: "Affects its security",
  out_of_scope_candidate: "Probably out of scope",
  in: "In scope",
  out: "Out of scope",
  not_applicable_pending_approval: "Not applicable, waiting for approval",
  conditionally_applicable: "Applicable under conditions",
  not_applicable_approval: "Requirement does not apply",
  scope_approval: "Component out of scope",
  migration_approval: "New version of an assessment",
  pack_advisory_review: "Defect in a compliance pack",
  evidenceCollection: "Evidence collection",
  evidenceValidation: "Evidence check",
  evidence_validation: "Evidence check",
  approve: "Approved",
  reject: "Rejected",
  human: "A person",
  ai: "The AI",
  core: "The platform",
  review: "A review",
  rule: "A rule of the compliance pack",
  new_pack: "New compliance pack",
  ai_review_request: "Question from the AI",
  source: "Written by",
  cause: "Why it was raised",
  request_human_review: "The AI asks for a review",
  verification_disagree: "The AI's check disagrees with the finding",
  pack: "Compliance pack",
};

export function label(code: string): string {
  const text = code.replaceAll("_", " ");
  return NAMES[code] ?? text.charAt(0).toUpperCase() + text.slice(1);
}
