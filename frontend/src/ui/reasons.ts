import type { Schemas } from "../api/client";

/**
 * Why Core refused or lowered something, for people who do not know its rules. Reasons that Core
 * already words plainly (LIFECYCLE_…, most with a number) are shown as they come.
 */
const TEXTS: Record<string, string> = {
  GUARDRAIL_G1_APPLICABILITY_UNRESOLVED: "Decide first whether the requirement applies.",
  GUARDRAIL_G1_NOT_APPLICABLE_UNAPPROVED: "“Not applicable” must be approved first.",
  GUARDRAIL_G2_NO_EVIDENCE: "There is no evidence for this requirement yet.",
  GUARDRAIL_G2_NO_EVIDENCE_FACTS: "Nobody has recorded yet what the evidence shows.",
  GUARDRAIL_G2_EVIDENCE_NOT_CITED: "Name the evidence for this requirement that you rely on.",
  GUARDRAIL_G2_EVIDENCE_TOO_OLD: "The evidence is older than the compliance pack allows.",
  GUARDRAIL_G2_ANSWERS_CONTRADICT: "Two pieces of evidence were recorded with answers that contradict each other.",
  GUARDRAIL_G2_NO_SUFFICIENCY_RULE: "The compliance pack does not say what is enough for this requirement.",
  GUARDRAIL_G2_SUFFICIENCY_NOT_MET: "The evidence does not show everything the compliance pack asks for.",
  GUARDRAIL_G2_VALIDATION_NOT_SUFFICIENT: "The evidence must be found sufficient first.",
  GUARDRAIL_G3_TRUST_TOO_LOW: "The compliance pack asks for evidence from a more reliable source.",
  GUARDRAIL_G3_PROCEDURES_MISSING: "The evidence was not checked in every way the compliance pack asks for.",
  GUARDRAIL_G4_DECLARATION_ONLY: "A statement or a draft by the AI alone is not enough. An assessor has to look at it.",
  GUARDRAIL_G5_VERIFICATION_REQUIRED: "This requirement is critical and needs an independent verification.",
  GUARDRAIL_G6_CITATION_UNRESOLVED: "A source that was named does not exist in the compliance pack.",
  GUARDRAIL_G7_APPROVAL_IN_FORCE: "“Not applicable” is waiting for approval or approved. Only its review changes it.",
  GUARDRAIL_G7_CORE_ONLY_VALUE: "This value is set by the platform only.",
  GUARDRAIL_G7_JUSTIFICATION_REQUIRED: "Give a reason why the requirement does not apply.",
  GUARDRAIL_G7_APPROVAL_REQUIRED: "A second person has to approve that the requirement does not apply.",
  GUARDRAIL_G8_NO_EVIDENCE_FOR_FAILURE: "“Not satisfied” needs evidence of the failure. Without evidence, choose “Missing evidence”.",
  GUARDRAIL_G8_EVIDENCE_NOT_CITED: "Name the evidence that shows the failure.",
  GUARDRAIL_G8_NA_FROM_MISSING_EVIDENCE: "Missing evidence is no reason for “not applicable”.",
  GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY:
    "Encryption, tokenisation or segmentation alone does not take a component out of scope. Say why it cannot affect the security of the data.",
  GUARDRAIL_G10_BLOCKED_NOT_COMPLETED: "A blocked test does not count as completed.",
  GUARDRAIL_G11_CORE_ONLY_VALUE: "This value is set by the platform only.",
  GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED: "The proof of the repair is not enough yet: an assessor has to record what it shows, and it must be from after the measure was opened.",
  GUARDRAIL_G11_REVIEW_REQUIRED: "A reviewer has to approve that this is closed.",
  GUARDRAIL_G12_NO_REQUIREMENTS: "The assessment has no requirements.",
  GUARDRAIL_G12_PACK_ADVISORY: "A defect was reported in this version of the compliance pack.",
  GUARDRAIL_G12_BLOCKED_TEST_SATISFIED: "A satisfied requirement has a test that could not be done.",
  GUARDRAIL_G12_EVIDENCE_OUTDATED:
    "The evidence of a satisfied requirement is no longer enough, for example because it is too old by now. Check the requirements again.",
  GUARDRAIL_G13_RESTRICTED_VOCABULARY: "The text must not claim a certification or official compliance.",
  GUARDRAIL_G14_CORE_ONLY_DIMENSION: "This value is set by the platform only.",
  GUARDRAIL_G14_BLOCKED_TEST: "A test for this requirement could not be done.",
  GUARDRAIL_G14_NO_BLOCKED_TEST: "“Blocked” is only for a requirement whose test could not be done.",
  GUARDRAIL_G15_SOD_AUTHOR: "You proposed this yourself. Somebody else has to accept it.",
  GUARDRAIL_G15_SOD_RUN_INITIATOR: "You started the AI run behind this. Somebody else has to accept it.",
  GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR: "You contributed to the evidence or recorded what it shows. Somebody else has to accept it.",
  GUARDRAIL_G16_AI_CONCLUSION_REVIEW: "A person has to review what the AI concluded.",
  TEXT_PROHIBITED_DATA: "The text contains data that must not be stored, such as a card number, a password or a key. Remove it.",
  DEPENDENT_FINDING_REOPENED: "The finding was reopened because something it relies on changed.",
  SOD_VIOLATION: "You asked for this or contributed to it. Somebody else has to decide.",
  EVIDENCE_READING_OWN: "You contributed this evidence. Somebody else has to record what it shows.",
  EVIDENCE_SUPERSEDED: "There is a newer version of this file. Load the page again and check it.",
  EVIDENCE_CHANGED: "The stored file is not the one that was checked, so it is not shown. Tell your administrator.",
  EVIDENCE_UNAVAILABLE: "The text of this file cannot be shown, for example because it is too long.",
  RESULTS_CHANGED: "The results have changed since you saw them. Load the page again and check them.",
  VERSION_REQUEST_PENDING: "A new version was already asked for. It is waiting under Reviews.",
  NOT_ELIGIBLE: "Your role does not decide this kind of review.",
  UNREAD_EVIDENCE: "There is new evidence that nobody has read. Load the page again.",
  NOTHING_TO_FIX: "This is no gap any more, or it needs a decision and not a measure.",
  REMEDIATION_ALREADY_OPEN: "There is already a measure for this requirement.",
  REMEDIATION_TRACKED: "A measure exists for this requirement. Change its state there.",
  REMEDIATION_CLOSED: "This measure is closed and cannot be changed any more.",
  CLOSURE_PENDING: "The repair is waiting for a decision. Take the report back first.",
  DUE_DATE_PAST: "The due date is in the past.",
  DUE_DATE_TOO_FAR: "The due date is too far in the future.",
  PROOF_NOT_FOUND: "This evidence does not belong to the requirement, or was not accepted.",
  PROOF_TOO_OLD: "This evidence was handed in before the measure was opened, so it does not prove the repair.",
  REPORT_LIMIT: "Too many reports were created for this assessment. Try again in an hour.",
  REPORTS_BUSY: "Too many files are being made right now. Try again in a moment.",
  REPORT_IN_PROGRESS: "Somebody else is creating a report of this assessment. Try again in a moment.",
  REPORT_UNCHANGED: "There is a report of these results already. Use that one.",
  REPORT_TOO_LARGE: "The report is too large to be created.",
  REPORT_APPROVED: "This report was approved already.",
  REVIEW_PENDING: "This report is already waiting for a review.",
  ENROLMENT_NOT_ALLOWED: "A passkey can only be added shortly after signing in.",
  STEP_UP_REQUIRED: "This needs your passkey.",
  STEP_UP_INVALID: "The passkey was not accepted. Nothing was changed. Try again.",
  REVIEW_SUBJECT_CHANGED: "The requirement has changed since this was asked. It can only be rejected.",
};

export function reason(violation: Schemas["Violation"]): string {
  return TEXTS[violation.code] ?? violation.message;
}

export function known(code: string): string | undefined {
  return TEXTS[code];
}
