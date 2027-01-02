import { vi } from "vitest";

export interface Call {
  method: string;
  path: string;
  headers: Headers;
  body: unknown;
}
type Answer = { status?: number; json?: unknown } | "unreachable" | "never" | "page";
type Handler = Answer | ((call: Call) => Answer);

/** Stands in for Core: answers by "METHOD /path" (without /api/v1) and records every call. */
export function fakeCore(routes: Record<string, Handler>) {
  const calls: Call[] = [];
  const all: Record<string, Handler> = { "GET /auth/csrf": { json: { token: "csrf-1" } }, ...routes };
  vi.stubGlobal("fetch", (url: string, init: RequestInit = {}): Promise<Response> => {
    // The session cookie goes to Core only, never to where files are stored.
    if (init.credentials !== (url.startsWith("/api/v1/") ? "same-origin" : "omit")) throw new Error("wrong credentials");
    const path = url.replace("/api/v1", "");
    const method = init.method ?? "GET";
    const call: Call = {
      method,
      path,
      headers: new Headers(init.headers),
      body: init.body instanceof FormData ? init.body : typeof init.body === "string" ? JSON.parse(init.body) : undefined,
    };
    calls.push(call);
    const handler = all[`${method} ${path}`];
    const answer = typeof handler === "function" ? handler(call) : (handler ?? { status: 404 });
    if (answer === "unreachable") return Promise.reject(new TypeError("network"));
    if (answer === "never") return new Promise(() => undefined);
    if (answer === "page") return Promise.resolve(new Response("<html>", { status: 200 }));
    const status = answer.status ?? 200;
    if (status === 204) return Promise.resolve(new Response(null, { status }));
    const type = status >= 400 ? "application/problem+json" : "application/json";
    return Promise.resolve(
      new Response(JSON.stringify(answer.json ?? {}), { status, headers: { "Content-Type": type } }),
    );
  });
  return { calls, routes: all, posts: (path: string) => calls.filter((c) => c.method === "POST" && c.path === path) };
}

/** The session now belongs to the other company, as after a sign-in in another tab. */
export const SWITCHED = {
  json: [{ membershipId: "m-0", tenantName: "Other company", kind: "member", roles: ["org_admin"], validTo: null, active: true }],
};

export function member(...roles: string[]) {
  return {
    "GET /me/memberships": {
      json: [
        { membershipId: "m-0", tenantName: "Other company", kind: "partner", roles: ["org_admin"], validTo: null, active: false },
        { membershipId: "m-1", tenantName: "Sample company", kind: "member", roles, validTo: null, active: true, singleAssessments: false },
      ],
    },
  };
}

/** An outside assessor whose access is limited to single assessments. */
export const ASSIGNED = {
  "GET /me/memberships": {
    json: [
      {
        membershipId: "m-1",
        tenantName: "Sample company",
        kind: "external_assessor",
        roles: ["external_assessor"],
        validTo: "2027-02-01T12:00:00Z",
        active: true,
        singleAssessments: true,
      },
    ],
  },
};

export const ORG = "0f000000-0000-4000-8000-000000000001";
export const ASSESSMENT = {
  assessmentId: "a-1",
  environmentId: "e-1",
  name: "Yearly check",
  currentVersionNo: 1,
  lifecycleState: "gap_analysis",
  packs: [{ packId: "sds-1", packVersion: "0.1.0", advisory: false, integrityFailed: false }],
  immutable: false,
  etag: '"av-1-1"',
};
export const COVERAGE = {
  totalRequirements: 7,
  applicable: 3,
  notApplicable: 1,
  conditionallyApplicable: 0,
  undetermined: 3,
  unassessed: 5,
  requiredEvidence: null,
  collectedEvidence: null,
  validatedEvidence: null,
  requiredTests: null,
  completedTests: null,
  blockedTests: null,
  requiredInterviews: null,
  heldInterviews: null,
  requiredObservations: null,
  madeObservations: null,
  requiredSpecialistReviews: null,
  requiredAssessorApprovals: 4,
  outstandingGaps: 2,
  label: "internal_readiness_not_official_score",
};
export function uploaded(changes: object = {}) {
  return {
    uploadId: "u-1",
    fileName: "review.csv",
    contentType: "text/csv",
    sizeBytes: 12,
    requirementIds: ["SDS-1.1"],
    stage: "accepted",
    reason: null,
    evidenceId: "ev-1",
    uploadedBy: "p-1",
    uploadedByMe: true,
    createdAt: new Date().toISOString(),
    ...changes,
  };
}
const HASH = "ab".repeat(32);
export const RECORD = {
  schemaVersion: "1.0",
  evidenceId: "ev-1",
  evidenceVersion: 1,
  tenantId: "t-1",
  sourceSystem: "portal",
  collectionMethod: "manual_upload",
  collector: { identity: "portal", version: "1" },
  collectedAt: "2026-12-28T10:00:00Z",
  integrityHash: HASH,
  classification: "confidential",
  trustLevel: "T2_manual_upload",
  pipeline: {
    malwareScan: "clean",
    originalSha256: "cd".repeat(32),
    dlp: { recogniserVersion: "1.0.0", outcome: "redacted", redactionCount: 2, categories: ["pan"] },
  },
  transformations: [{ step: "redact", tool: "psc-dlp", version: "1.0.0", at: "2026-12-28T10:00:01Z" }],
  mappings: { requirements: [{ packId: "sds-1", requirementId: "SDS-1.1" }], findings: [] },
};
export const REQUIREMENT = {
  requirementId: "SDS-1.2",
  packId: "sds-1",
  title: "Review keys annually",
  critical: false,
  applicability: "undetermined",
  evidenceCollection: "not_requested",
  evidenceValidation: "not_validated",
  testing: "not_required",
  finding: "not_assessed",
  remediation: "none",
  approval: "not_required",
  etag: '"rs-1-1"',
};
export const PASSKEY = {
  credentialId: "k-1",
  label: "Work laptop",
  status: "active",
  aaguid: null,
  createdAt: "2026-12-28T10:00:00Z",
  lastUsedAt: null,
};
export const RESULTS = { fingerprint: "f".repeat(64), findings: { satisfied: 1, insufficient_evidence: 2 } };
export function progress(state: string, ...nextSteps: object[]) {
  return { json: { state, cancellable: true, nextSteps, results: RESULTS, unreadEvidence: [] } };
}
export const step = (to: string, ...blocking: object[]) => ({ to, completion: to === "approved_readiness", blocking });
/** Not led by the AI, as every assessment begins. */
export const LEAD = {
  available: true,
  led: false,
  ledByMe: false,
  since: null,
  waiting: null,
  waitingStep: null,
  messages: [],
  progress: { total: 3, judged: 1, leftToPerson: 1, waiting: 1, undetermined: 0, notApplicable: 0, forPerson: [{ requirementId: "SDS-1.2", reason: "ai_asked" }], withoutOpinion: [] },
};
export const LISTS = {
  "GET /organizations": { json: { items: [{ organizationId: ORG, name: "Europe" }], nextCursor: null } },
  "GET /organizations?limit=200": { json: { items: [{ organizationId: ORG, name: "Europe" }], nextCursor: null } },
  [`GET /assessments?organizationId=${ORG}`]: { json: { items: [ASSESSMENT], nextCursor: null } },
  [`GET /assessments?organizationId=${ORG}&limit=200`]: { json: { items: [ASSESSMENT], nextCursor: null } },
  [`GET /organizations/${ORG}/products`]: { json: { items: [{ productId: "p-1", name: "Checkout" }] } },
  "GET /products/p-1/environments": { json: [{ environmentId: "e-1", name: "Live", kind: "production" }] },
  "GET /packs": {
    json: [
      { packId: "sds-1", name: "Sample standard", versions: [{ version: "0.1.0", state: "published", advisories: [] }] },
      { packId: "old", name: "Withdrawn standard", versions: [{ version: "1", state: "withdrawn", advisories: [] }] },
    ],
  },
  "GET /assessments/a-1": { json: ASSESSMENT },
  "GET /assessments/a-1/coverage": { json: COVERAGE },
  "GET /assessments/a-1/look-again": { json: { items: [] } },
  "GET /assessments/a-1/evidence-definitions": { json: { items: [] } },
  "GET /assessments/a-1/progress": progress("gap_analysis", step("reporting"), step("remediation")),
  "GET /assessments/a-1/scope-decisions": { json: [] },
  "GET /assessments/a-1/profile": {
    json: {
      architecture: { architectureVersionId: "av-1", versionNo: 1 },
      latestArchitecture: { architectureVersionId: "av-1", versionNo: 1 },
      current: true,
      changedFacts: [],
      affectedComponents: [],
      affectedScopeDecisions: [],
      affectedRequirements: [],
      undecidedComponents: [],
    },
  },
  "GET /assessments/a-1/evidence-uploads?limit=200": { json: { items: [], nextCursor: null } },
  "GET /assessments/a-1/requirements?limit=200": { json: { items: [REQUIREMENT], nextCursor: null } },
  "GET /assessments/a-1/requirements/SDS-1.2/evidence": { json: { definitions: [], items: [] } },
  "GET /assessments/a-1/assessor-notes?requirementId=SDS-1.2": { json: { items: [], nextCursor: null } },
  "GET /ai-status": { json: { mode: "off" } },
  "GET /assessments/a-1/ai-lead": { json: LEAD },
  "GET /assessments/a-1/requirements/SDS-1.2/ai-results": { json: { items: [] } },
  "GET /reviews": { json: { items: [], nextCursor: null } },
  "GET /me/webauthn/credentials": { json: [PASSKEY] },
};
