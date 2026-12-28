/** Codes of the API as readable text. An unknown code (a newer Core) is shown as it is. */
const NAMES: Record<string, string> = {
  org_admin: "Administrator",
  readonly_auditor: "Read-only auditor",
  lab_reviewer: "Laboratory reviewer",
  pan: "Card number",
  cvv: "Card verification code",
  T0_ai_generated_draft: "Draft written by AI",
  approved_readiness: "Readiness approved (internal)",
};

export function label(code: string): string {
  const text = code.replaceAll("_", " ");
  return NAMES[code] ?? text.charAt(0).toUpperCase() + text.slice(1);
}
