import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Schemas } from "./api/client";
import { forgetSession } from "./api/client";
import { digest } from "./api/passkey";
import { ORG, uploaded } from "./test/core";
import { accessible, assertion, challenge, click, core, fill, open, passkeys, signedWhatWasSent } from "./test/page";

const TARGET = "https://practice.psc.test:8443";
const PAGE = `/organizations/${ORG}/assessments/a-1/tests`;
const TESTS = "GET /assessments/a-1/required-tests";
const PLANS = "GET /assessments/a-1/test-plans";

const test = (changes: Partial<Schemas["RequiredTest"]> = {}): Schemas["RequiredTest"] => ({
  testId: "T-TLS",
  objective: "Only strong encryption is offered",
  methodology: "Scan",
  requirementIds: ["SDS-1.1"],
  tool: "psc-web-check",
  toolName: "Own checks",
  profiles: [{ profileId: "tls-default", maxRequestsPerSecond: 5 }],
  frequency: "quarterly",
  limitations: "Does not replace a penetration test.",
  state: "planned",
  blockedCode: null,
  blockedReason: null,
  inPlan: false,
  attributes: [
    { name: "frequency", values: ["on_demand"] },
    { name: "credentials", values: [] },
    { name: "existing_coverage", values: ["none_by_platform"] },
  ],
  ...changes,
});
const needed = (mayPlan: boolean, ...items: object[]) => ({ json: { items, targets: [TARGET], mayPlan } });
const proof = (changes: object = {}) => ({
  ownershipProofId: "o-1",
  target: TARGET,
  method: "http_file",
  location: `${TARGET}/.well-known/psc-challenge/o-1`,
  challenge: "abc-challenge",
  status: "pending",
  checkedAt: null,
  expiresAt: null,
  ...changes,
});
const permission = (changes: object = {}) => ({
  authorizationId: "z-1",
  revision: 1,
  state: "signed",
  signedBy: "security@example.test",
  signedAt: "2026-12-29T10:00:00Z",
  validUntil: "2027-01-29T10:00:00Z",
  documentSha256: "ab".repeat(32),
  approvedBy: null,
  approvedAt: null,
  reviewId: "r-1",
  mayRevoke: true,
  ...changes,
});
const plan = (changes: object = {}) => ({
  testPlanId: "tp-1",
  assessmentId: "a-1",
  revision: 1,
  planDigest: "cd".repeat(32),
  tests: [{ testId: "T-TLS", tool: "psc-web-check", profileId: "tls-default" }],
  targets: [{ target: TARGET, proofStatus: "missing", proof: null }],
  window: { notBefore: "2026-12-30T00:00:00Z", notAfter: "2027-01-05T12:00:00Z" },
  limits: { requestsPerSecond: 2, maxRequests: 500, maxMinutes: 10 },
  intrusive: false,
  status: "awaiting_authorization",
  authorization: null,
  authoredByMe: false,
  lastAuthor: "manager@example.test",
  updatedAt: "2026-12-29T10:00:00Z",
  maySign: false,
  signRefusal: "author",
  etag: '"tp-1"',
  ...changes,
});
const JOBS = "GET /test-plans/tp-1/jobs";
const job = (changes: Partial<Schemas["TestJob"]> = {}): Schemas["TestJob"] => ({
  jobId: "j-1",
  testId: "T-TLS",
  target: TARGET,
  status: "running",
  toolVersion: null,
  requests: null,
  error: null,
  evidenceId: null,
  createdAt: "2026-12-30T10:00:00Z",
  startedAt: "2026-12-30T10:00:05Z",
  endedAt: null,
  mayCancel: true,
  ...changes,
});
function portal(role: string, tests: object, plans: object[], routes: Parameters<typeof core>[1] = {}) {
  return core(role, { [TESTS]: tests, [PLANS]: { json: plans }, [JOBS]: { json: [] }, ...routes });
}

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("security tests of an assessment", () => {
  const permitted = plan({ status: "authorized", authorization: permission({ state: "approved" }) });

  it("runs a permitted test and can stop it", async () => {
    const calls = portal("compliance_manager", needed(true, test({ state: "authorized", inPlan: true })), [permitted], {
      "POST /test-plans/tp-1/jobs": { status: 201, json: job({ status: "queued" }) },
      "POST /test-jobs/j-1/cancel": { json: job({ status: "cancelled" }) },
    });
    open(PAGE);
    const run = await screen.findByRole("button", { name: "Run: T-TLS" });
    calls.routes[JOBS] = { json: [job()] };
    fireEvent.click(run);
    expect(await screen.findByText("A test is running. This page follows it.")).toBeTruthy();
    expect(calls.posts("/test-plans/tp-1/jobs")[0]?.body).toEqual({ testId: "T-TLS" });
    // One at a time.
    expect(screen.queryByRole("button", { name: /^Run/ })).toBeNull();
    await accessible();
    calls.routes[JOBS] = { json: [job({ status: "cancelled", error: "cancelled", mayCancel: false })] };
    click("Stop this test: T-TLS");
    expect(await screen.findByText(/Stopped; there is no result/)).toBeTruthy();
    expect(screen.getByText("Somebody stopped it.")).toBeTruthy();
    expect(await screen.findByRole("button", { name: "Run again: T-TLS" })).toBeTruthy();
  });

  it("leads to the result, and never calls a missing result a good one", async () => {
    portal("internal_assessor", needed(false, test({ state: "completed", inPlan: true })), [permitted], {
      [JOBS]: {
        json: [
          job({ status: "completed", evidenceId: "e-1", requests: 31, toolVersion: "1.0.0", endedAt: "2026-12-30T10:01:00Z", mayCancel: false }),
          job({ jobId: "j-0", status: "blocked", error: "image_missing", mayCancel: false }),
        ],
      },
    });
    open(PAGE);
    const link = await screen.findByRole("link", { name: "See the result of T-TLS" });
    expect(link.getAttribute("href")).toBe(`/organizations/${ORG}/assessments/a-1/requirements/SDS-1.1/evidence/e-1`);
    expect(screen.getByText(/does not say what it found/)).toBeTruthy();
    expect(screen.getByText(/Could not be done; there is no result/)).toBeTruthy();
    expect(screen.getByText("The program for this test is not on this machine.")).toBeTruthy();
    expect(screen.queryByRole("button", { name: /Run|Stop this/ })).toBeNull();
    await accessible();
  });

  it("shows what is needed, what cannot be done and why, and hides what is not needed", async () => {
    portal(
      "readonly_auditor",
      needed(
        false,
        test(),
        test({ testId: "T-NET", objective: "Few ports are open", state: "blocked", tool: null, toolName: null, blockedCode: "tool_not_enabled", blockedReason: "Nmap: The licence is not checked" }),
        test({ testId: "T-OLD", objective: "Something else", state: "not_needed" }),
      ),
      [],
    );
    open(PAGE);
    expect(await screen.findByText("Needed, not planned yet; done with: Own checks")).toBeTruthy();
    expect(screen.getByText("Nmap: The licence is not checked")).toBeTruthy();
    expect(screen.getByText(/replaces neither/)).toBeTruthy();
    // What nobody has said about a test is named.
    fireEvent.click(screen.getAllByText("What is known about this test")[0] as HTMLElement);
    expect(screen.getAllByText("on demand")[0]).toBeTruthy();
    expect(screen.getAllByText("Unknown")[0]).toBeTruthy();
    expect(screen.getAllByText(/^None by this platform/)[0]).toBeTruthy();
    expect(screen.queryByText("Something else")).toBeNull();
    expect(await screen.findByText("There is no plan yet.")).toBeTruthy();
    // An auditor only reads.
    for (const name of [/cannot be done/, /Plan the tests/, /Stop everything/]) {
      expect(screen.queryByRole("button", { name })).toBeNull();
    }
    await accessible();
    click("Show also the 1 not needed");
    expect(screen.getByText("Something else")).toBeTruthy();
  });

  it("saves a plan with whole days and limits", async () => {
    const calls = portal("compliance_manager", needed(true, test()), [], {
      "POST /assessments/a-1/test-plans": { status: 201, json: plan() },
    });
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "Plan the tests" }));
    await accessible();
    fill("First day", "2026-12-30");
    fill("Last day", "2027-01-05");
    fill("Requests in a second, at most", "3");
    click("Save the plan");
    expect(await screen.findByText("The plan was saved.")).toBeTruthy();
    expect(calls.posts("/assessments/a-1/test-plans")[0]?.body).toEqual({
      tests: [{ testId: "T-TLS", profileId: "tls-default" }],
      targets: [TARGET],
      window: {
        notBefore: new Date("2026-12-30T00:00:00").toISOString(),
        notAfter: new Date("2027-01-05T23:59:59").toISOString(),
      },
      limits: { requestsPerSecond: 3, maxRequests: 500, maxMinutes: 10 },
    });
  });

  it("changes a plan only in the state it was read, and warns that the permission ends", async () => {
    const calls = portal("compliance_manager", needed(true, test({ state: "authorized", inPlan: true })), [plan({ authorization: permission({ state: "approved" }) })], {
      "PUT /test-plans/tp-1": { status: 412, json: { code: "PRECONDITION_FAILED", detail: "The resource has changed" } },
    });
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "Change the plan" }));
    expect(screen.getByText("A change ends the signature and the approval of this plan.")).toBeTruthy();
    click("Save the plan");
    expect(await screen.findByText(/Load the page again and check it/)).toBeTruthy();
    expect(calls.calls.find((c) => c.method === "PUT")?.headers.get("If-Match")).toBe('"tp-1"');
  });

  it("offers no plan where nothing can be tested", async () => {
    portal("compliance_manager", { json: { items: [test()], targets: [], mayPlan: true } }, []);
    open(PAGE);
    expect(await screen.findByText(/There is nothing to test here/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Plan the tests" })).toBeNull();
  });

  it("proves control over the website with a file", async () => {
    const waiting = plan({ targets: [{ target: TARGET, proofStatus: "pending", proof: proof() }] });
    const calls = portal("compliance_manager", needed(true, test()), [plan()], {
      "POST /test-plans/tp-1/ownership-proofs": { status: 201, json: proof() },
      "POST /ownership-proofs/o-1/verification": { json: proof({ status: "failed" }) },
    });
    open(PAGE);
    const start = await screen.findByRole("button", { name: "Prove control over the website" });
    calls.routes[PLANS] = { json: [waiting] };
    fireEvent.click(start);
    expect(await screen.findByText("abc-challenge")).toBeTruthy();
    expect(calls.posts("/test-plans/tp-1/ownership-proofs")[0]?.body).toEqual({ target: TARGET, method: "http_file" });
    await accessible();
    click("Check the file");
    expect(await screen.findByText("The file was not found, or it holds something else.")).toBeTruthy();
  });

  it("lets the named person sign exactly this plan with their own document", async () => {
    passkeys();
    const calls = portal(
      "security_manager",
      needed(true, test()),
      [plan({ maySign: true, signRefusal: null, targets: [{ target: TARGET, proofStatus: "verified", proof: proof({ status: "verified", expiresAt: "2027-03-01T00:00:00Z" }) }] })],
      {
        ...challenge,
        "GET /assessments/a-1/evidence-uploads?limit=200": {
          json: {
            items: [
              uploaded({ uploadId: "u-1", fileName: "permission.pdf" }),
              uploaded({ uploadId: "u-2", fileName: "of-a-colleague.pdf", uploadedByMe: false }),
              uploaded({ uploadId: "u-3", fileName: "unchecked.pdf", stage: "scanning" }),
            ],
            nextCursor: null,
          },
        },
        "POST /test-plans/tp-1/authorizations": { status: 201, json: { authorizationId: "z-1", reviewId: "r-1" } },
      },
    );
    open(PAGE);
    const form = await screen.findByRole("form", { name: "Sign the plan" });
    const choice = await within(form).findByLabelText<HTMLSelectElement>("Signed document");
    expect([...choice.options].map((o) => o.value)).toEqual(["", "u-1"]);
    expect(within(form).getByText(/does not check whether the document is legally valid/)).toBeTruthy();
    fireEvent.change(choice, { target: { value: "u-1" } });
    await accessible();
    click("Confirm with your passkey");
    expect(await screen.findByText(/A third person has to approve it/)).toBeTruthy();
    const sent = await signedWhatWasSent(calls, "/test-plans/tp-1/authorizations", {
      action: "signTestAuthorization",
      resourceType: "test_plan",
      resourceId: "tp-1",
    });
    expect(sent?.body).toMatchObject({ planDigest: "cd".repeat(32), signedDocumentUploadId: "u-1" });
  });

  it("says why somebody cannot sign", async () => {
    portal("security_manager", needed(true, test()), [plan({ signRefusal: "not_signatory" })]);
    open(PAGE);
    expect(await screen.findByText(/Two administrators have to name you/)).toBeTruthy();
    expect(screen.queryByRole("form", { name: "Sign the plan" })).toBeNull();
  });

  it("withdraws a permission and stops everything without a passkey", async () => {
    const calls = portal("org_admin", needed(false, test({ state: "authorized" })), [plan({ authorization: permission({ state: "approved", approvedBy: "third@example.test", approvedAt: "2026-12-29T11:00:00Z" }) })], {
      "POST /test-authorizations/z-1/revocation": { json: { ended: 1, left: 0 } },
      "POST /testing/emergency-stop": { json: { ended: 1, left: 1 } },
    });
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "Withdraw the permission" }));
    expect(await screen.findByText("The permission was withdrawn.")).toBeTruthy();
    click("Stop everything…");
    expect(calls.posts("/testing/emergency-stop")).toHaveLength(0);
    click("Stop all tests of the company");
    expect(await screen.findByText(/NOT everything stopped: 1 permission/)).toBeTruthy();
    expect(calls.posts("/step-up/challenges")).toHaveLength(0);
  });

  it("records that a test cannot be done, and takes that back", async () => {
    const calls = portal("compliance_manager", needed(true, test({ inPlan: true })), [], {
      "PUT /assessments/a-1/required-tests/T-TLS/block": { json: test() },
    });
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "This test cannot be done: T-TLS" }));
    expect(screen.getByText(/A permission for the plan ends/)).toBeTruthy();
    fill("Why", "no_access");
    fill("Explain it", "The site is not reachable");
    await accessible();
    calls.routes[TESTS] = needed(true, test({ state: "blocked", blockedCode: "no_access", blockedReason: "The site is not reachable" }));
    click("Save");
    expect(await screen.findByText("Recorded. The test does not count as done.")).toBeTruthy();
    fireEvent.click(await screen.findByRole("button", { name: "The test can be done after all: T-TLS" }));
    expect(await screen.findByText("The test is needed again.")).toBeTruthy();
    expect(calls.calls.filter((c) => c.method === "PUT").map((c) => c.body)).toEqual([
      { blocked: true, reasonCode: "no_access", reason: "The site is not reachable" },
      { blocked: false },
    ]);
  });
});

describe("who signs for security tests", () => {
  const person = (changes: object) => ({
    membershipId: "m-2",
    email: "security@example.test",
    kind: "member",
    roles: ["security_manager"],
    productIds: null,
    validFrom: "2026-12-01T00:00:00Z",
    validTo: null,
    activeCredentials: 1,
    ended: false,
    testingSignatory: "none",
    signatoryProposedByMe: false,
    ...changes,
  });

  it("is proposed by one administrator and confirmed by another", async () => {
    passkeys();
    const list = (changes: object) => ({ json: { items: [person(changes), person({ membershipId: "m-3", email: "limited@example.test", productIds: ["p-1"] })], nextCursor: null } });
    const calls = core("org_admin", {
      ...challenge,
      "GET /memberships": list({}),
      "POST /memberships/m-2/testing-signatory": { json: { membershipId: "m-2", state: "proposed" } },
    });
    open("/administration/people");
    fireEvent.click(await screen.findByRole("button", { name: "Test signatory: security@example.test" }));
    expect(screen.queryByRole("button", { name: /Test signatory: limited@example.test/ })).toBeNull();
    await screen.findByRole("button", { name: "Confirm with your passkey" });
    await accessible();
    calls.routes["GET /memberships"] = list({ testingSignatory: "proposed", signatoryProposedByMe: true });
    click("Confirm with your passkey");
    expect(await screen.findByText(/A second administrator has to confirm this\.$/, { selector: "[role=status]" })).toBeTruthy();
    const sent = calls.posts("/memberships/m-2/testing-signatory")[0];
    expect(sent?.body).toEqual({ decision: "approve" });
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
    const subject = { action: "designateTestingSignatory", resourceType: "membership", resourceId: "m-2" };
    expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({
      ...subject,
      resourceDigest: await digest(subject, { decision: "approve" }),
    });

    // Whoever proposed it can only take it back.
    await waitFor(() => screen.getByText(/Proposed to sign/));
    fireEvent.click(screen.getByRole("button", { name: "Test signatory: security@example.test" }));
    expect(await screen.findByRole("form", { name: "security@example.test no longer signs for security tests" })).toBeTruthy();
  });
});
