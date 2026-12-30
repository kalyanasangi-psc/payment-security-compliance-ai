import { cleanup, fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { ASSESSMENT, ORG, progress, step } from "./test/core";
import { accessible, challenge, click, core, fill, open, passkeys, signedWhatWasSent } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const FINDINGS = "GET /assessments/a-1/findings?limit=200";
const MEASURES = "GET /assessments/a-1/remediations";
const FINDING = {
  findingId: "v-1:SDS-1.2",
  requirementId: "SDS-1.2",
  title: "Review keys annually",
  gapClass: "potential_weakness",
  fixable: true,
  critical: false,
  applicability: "applicable",
  status: "not_satisfied",
  humanAccepted: false,
  rationale: "The review is missing.",
  evidenceIds: [],
  label: "internal_readiness",
  remediation: null as object | null,
};
const UNDECIDED = {
  ...FINDING,
  findingId: "v-1:SDS-1.3",
  requirementId: "SDS-1.3",
  gapClass: "unresolved_applicability",
  fixable: false,
  rationale: null,
};
const MEASURE = {
  remediationId: "m-1",
  findingId: "v-1:SDS-1.2",
  assessmentId: "a-1",
  requirementId: "SDS-1.2",
  title: "Review keys annually",
  gapClass: "potential_weakness",
  recommendation: "Review all keys <b>now</b>",
  securityImpact: "Old keys stay in use",
  priority: "high",
  affectedComponents: ["key-store"],
  ownerUserId: "p-2",
  owner: "owner@one.example.test",
  ownedByMe: false,
  dueDate: "2026-01-02",
  overdue: true,
  retestRequired: true,
  status: "open",
  carriedOver: false,
  versionClosed: false,
  mayChange: true,
  mayReport: true,
  openedAt: "2026-12-28T10:00:00Z",
  closedAt: null,
  etag: '"rm-1"',
};
const PROOF = { evidenceId: "ev-2", fileName: "review.csv", receivedAt: "2026-12-28T11:00:00Z", read: false, named: false };
const EVENT = {
  kind: "created",
  changes: {},
  comment: null as string | null,
  by: "manager@one.example.test",
  at: "2026-12-28T10:00:00Z",
};
const findings = (...items: object[]) => ({
  [FINDINGS]: {
    json: { items, nextCursor: null, counts: { potential_weakness: 1, unresolved_applicability: 1 }, mayCreateRemediation: true },
  },
});
const measures = (...items: object[]) => ({ [MEASURES]: { json: { items, nextCursor: null } } });
const measure = (changes: object = {}, detail: object = {}) => ({
  "GET /remediations/m-1": {
    json: {
      remediation: { ...MEASURE, ...changes },
      expectedEvidence: [{ definitionId: "SDS-EV-KEYREV", title: "Annual key review record" }],
      retestProcedures: ["SDS-1.2.a"],
      needsSystemEvidence: false,
      testsAgain: [],
      proof: [PROOF],
      history: [EVENT],
      ...detail,
    },
  },
});
const OWNERS = {
  "GET /assessments/a-1/remediation-owners": { json: { items: [{ userId: "p-2", email: "owner@one.example.test" }] } },
};
const refused = (code: string, status = 422) => ({ status, json: { code, title: "Refused", status } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("gaps", () => {
  it("groups them and offers a measure only where one helps", async () => {
    core("compliance_manager", { ...findings(FINDING, UNDECIDED), ...measures(MEASURE) });
    open(`${BASE}/gaps`);
    await screen.findByRole("heading", { name: "Potential weakness (1)" });
    expect(screen.getByText("Internal readiness, not an official score.")).toBeTruthy();
    expect(screen.getByRole("link", { name: "Plan a measure for SDS-1.2" }).getAttribute("href")).toBe(
      `${BASE}/gaps/v-1%3ASDS-1.2/measure`,
    );
    expect(screen.queryByRole("link", { name: "Plan a measure for SDS-1.3" })).toBeNull();
    expect(screen.getByText("Needs a decision, not a measure")).toBeTruthy();
    expect(await screen.findByText("Overdue")).toBeTruthy();
    await accessible();
  });

  it("shows who works on it", async () => {
    core("readonly_auditor", {
      ...findings({
        ...FINDING,
        remediation: { remediationId: "m-1", status: "closure_submitted", priority: "low", owner: null, dueDate: "2027-01-05", overdue: false },
      }),
      ...measures(),
    });
    open(`${BASE}/gaps`);
    const link = await screen.findByRole("link", { name: "Measure for SDS-1.2" });
    expect(link.textContent).toBe("Reported as done");
    expect(link.getAttribute("href")).toBe(`${BASE}/measures/m-1`);
    expect(await screen.findByText("There are no measures yet.")).toBeTruthy();
  });

  it("shows the responsible person only their measures", async () => {
    const calls = core("evidence_contributor", measures({ ...MEASURE, ownedByMe: true }));
    open(`${BASE}/gaps`);
    expect(await screen.findByRole("cell", { name: "You" })).toBeTruthy();
    expect(calls.calls.some((c) => c.path.includes("/findings"))).toBe(false);
  });

  it("says that there are none, or that they cannot be loaded", async () => {
    const calls = core("product_owner", { ...findings(), ...measures() });
    open(`${BASE}/gaps`);
    expect(await screen.findByText("There are no gaps at present.")).toBeTruthy();
    cleanup();
    calls.routes[FINDINGS] = { status: 403, json: { code: "FORBIDDEN", title: "Forbidden", status: 403 } };
    open(`${BASE}/gaps`);
    expect((await screen.findByRole("alert")).textContent).toContain("not allowed");
  });
});

describe("a measure", () => {
  const CREATE = "/findings/v-1%3ASDS-1.2/remediations";

  it("is planned with everything it needs", async () => {
    const calls = core("security_manager", {
      ...OWNERS,
      ...measure(),
      [`POST ${CREATE}`]: refused("REMEDIATION_ALREADY_OPEN", 409),
    });
    open(`${BASE}/gaps/v-1%3ASDS-1.2/measure`);
    await screen.findByRole("form", { name: "Plan a measure" });
    fill("What is to be done", "Review all keys");
    fill("What can happen if it is not done", "Old keys stay in use");
    fill("Affected components, one per line", "key-store\n\n hsm \nkey-store");
    fill("Priority", "high");
    fill("Responsible person", "p-2");
    fill("Due date", "2099-01-02");
    await accessible();
    click("Save the measure");
    expect((await screen.findByRole("alert")).textContent).toContain("already a measure");
    calls.routes[`POST ${CREATE}`] = { status: 201, json: { remediationId: "m-1" } };
    click("Save the measure");
    await waitFor(() => { expect(window.location.pathname).toBe(`${BASE}/measures/m-1`); });
    expect(calls.posts(CREATE)[1]?.body).toEqual({
      recommendation: "Review all keys",
      securityImpact: "Old keys stay in use",
      priority: "high",
      affectedComponents: ["key-store", "hsm"],
      ownerUserId: "p-2",
      dueDate: "2099-01-02",
      retestRequired: true,
    });
  });

  it("shows its text as text, and what proves the repair", async () => {
    core("compliance_manager", measure({}, { needsSystemEvidence: true }));
    open(`${BASE}/measures/m-1`);
    expect((await screen.findByText("Review all keys <b>now</b>")).children).toHaveLength(0);
    expect(screen.getByText("Annual key review record")).toBeTruthy();
    expect(screen.getByText(/uploaded files are not enough/)).toBeTruthy();
    expect(screen.getByRole("link", { name: "Upload proof" }).getAttribute("href")).toBe(
      `${BASE}/evidence/new?requirement=SDS-1.2`,
    );
    await accessible();
  });

  it("sends only what was changed", async () => {
    const calls = core("compliance_manager", {
      ...OWNERS,
      ...measure({ dueDate: "2099-01-02" }),
      "PATCH /remediations/m-1": refused("CLOSURE_PENDING", 409),
    });
    open(`${BASE}/measures/m-1`);
    fireEvent.click(await screen.findByRole("button", { name: "Change the measure…" }));
    fireEvent.change(await screen.findByLabelText("Priority"), { target: { value: "low" } });
    click("Save the changes");
    expect((await screen.findByRole("alert")).textContent).toContain("Take the report back first");
    calls.routes["PATCH /remediations/m-1"] = { json: MEASURE };
    click("Save the changes");
    await screen.findByText("Your changes were saved.");
    const sent = calls.calls.filter((c) => c.method === "PATCH");
    expect(sent[1]?.body).toEqual({ priority: "low" });
    expect(sent[1]?.headers.get("If-Match")).toBe('"rm-1"');
  });

  it("is reported with the evidence that proves it", async () => {
    const calls = core("evidence_contributor", {
      ...measure({ mayChange: false }),
      "POST /remediations/m-1/closure": refused("PROOF_TOO_OLD"),
    });
    open(`${BASE}/measures/m-1`);
    await screen.findByRole("form", { name: "Report as done" });
    expect(screen.queryByRole("button", { name: "Change the measure…" })).toBeNull();
    click("Report as done"); // nothing chosen, nothing sent
    fireEvent.click(screen.getByLabelText("review.csv"));
    fill("Comment", "All keys reviewed");
    click("Report as done");
    expect((await screen.findByRole("alert")).textContent).toContain("before the measure was opened");
    calls.routes["POST /remediations/m-1/closure"] = { status: 202, json: { reviewId: "r-1" } };
    click("Report as done");
    await waitFor(() => { expect(calls.posts("/remediations/m-1/closure")).toHaveLength(2); });
    expect(calls.posts("/remediations/m-1/closure")[1]?.body).toEqual({
      closureEvidenceIds: ["ev-2"],
      comment: "All keys reviewed",
    });
  });

  it("can be taken back while it waits for a decision", async () => {
    const calls = core("compliance_manager", {
      ...measure({ status: "closure_submitted", mayReport: false }),
      "PATCH /remediations/m-1": { json: MEASURE },
    });
    open(`${BASE}/measures/m-1`);
    fireEvent.click(await screen.findByRole("button", { name: "Take the report back" }));
    await screen.findByText(/The report was taken back/);
    expect(calls.calls.find((c) => c.method === "PATCH")?.body).toEqual({ status: "in_progress" });
    expect(screen.queryByRole("form", { name: "Report as done" })).toBeNull();
  });

  it("says which tests have to be done again, and starts one", async () => {
    const again = { testId: "SDS-T-WEB", objective: "The website has no serious weakness", done: false, named: false, testPlanId: "tp-1" };
    const calls = core("compliance_manager", {
      ...measure({}, { testsAgain: [again, { ...again, testId: "SDS-T-TLS", done: true, testPlanId: null }] }),
      "POST /test-plans/tp-1/jobs": { status: 201, json: {} },
    });
    open(`${BASE}/measures/m-1`);
    expect(await screen.findByText("Not done since the measure was opened.")).toBeTruthy();
    expect(screen.getByText("Done again, but not named as proof yet.")).toBeTruthy();
    await accessible();
    click("Test again: SDS-T-WEB");
    expect(await screen.findByText("The test was started. Its result appears under Tests.")).toBeTruthy();
    expect(calls.posts("/test-plans/tp-1/jobs")[0]?.body).toEqual({ testId: "SDS-T-WEB" });
    expect(screen.queryByRole("button", { name: "Test again: SDS-T-TLS" })).toBeNull();
  });

  it("shows its history", async () => {
    core(
      "readonly_auditor",
      measure(
        { status: "closed", mayChange: false, mayReport: false, versionClosed: true },
        {
          history: [
            EVENT,
            { ...EVENT, kind: "changed", changes: { dueDate: "2027-01-05", priority: "low", retestRequired: "false" }, at: "2026-12-28T11:00:00Z" },
            { ...EVENT, kind: "accepted", comment: "Looks good", by: null, at: "2026-12-28T12:00:00Z" },
          ],
        },
      ),
    );
    open(`${BASE}/measures/m-1`);
    await screen.findByText("Repair accepted");
    expect(screen.getByText("Priority: Low")).toBeTruthy();
    expect(screen.getByText("Test again: No")).toBeTruthy();
    expect(screen.getByText("Looks good")).toBeTruthy();
    expect(screen.getByText(/closed version of the assessment/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /Change|started/ })).toBeNull();
  });

  it("is not shown to people without access", async () => {
    core("compliance_manager");
    open(`${BASE}/measures/m-1`);
    expect((await screen.findByRole("alert")).textContent).toContain("no access");
  });
});

describe("the review of a repair", () => {
  it("shows the proof and leads to the measure", async () => {
    core("internal_assessor", {
      "GET /reviews/r-1": {
        json: {
          task: {
            reviewId: "r-1", kind: "remediation_closure", subjectRef: "SDS-1.2", subject: "SDS-1.2", status: "open",
            assessmentId: "a-1", assessmentName: "Yearly check", organizationId: ORG, createdAt: "2026-12-28T10:00:00Z",
            dueAt: "2027-01-05T10:00:00Z", expiresAt: "2027-02-05T10:00:00Z", overdue: false, etag: '"rt-1"',
          },
          title: "Review keys annually",
          details: [
            { name: "requirement", value: "SDS-1.2" },
            { name: "measure", value: "m-1" },
            { name: "measure_opened", value: "2026-12-28T10:00:00Z" },
            { name: "proof", value: "one.csv" },
            { name: "proof", value: "two.csv" },
            { name: "proof_state", value: "not_enough" },
          ],
          requestedBy: "owner@one.example.test", requestedByMe: false, systemRaised: false, assignedToMe: false,
          myUserId: "p-1", refusal: null, decision: null, comment: null, decidedBy: null, decidedAt: null, requestedChanges: [],
        },
      },
    });
    open("/reviews/r-1");
    await screen.findByRole("heading", { name: "Gap repaired" });
    expect(screen.getByText("one.csv")).toBeTruthy();
    expect(screen.getByText("two.csv")).toBeTruthy();
    expect(screen.getByText(/Not enough yet/)).toBeTruthy();
    expect(screen.getByRole("link", { name: "See the measure and its history" }).getAttribute("href")).toBe(`${BASE}/measures/m-1`);
    expect(screen.getByRole("link", { name: "See the requirement" }).getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
    await accessible();
  });
});

describe("completing with unread evidence", () => {
  it("asks for a confirmation and sends it", async () => {
    passkeys();
    const ready = progress("final_review", step("approved_readiness"));
    const calls = core("compliance_manager", {
      ...challenge,
      "GET /assessments/a-1": { json: { ...ASSESSMENT, lifecycleState: "final_review" } },
      "GET /assessments/a-1/progress": { json: { ...ready.json, unreadEvidence: [{ requirementId: "SDS-1.2", files: 2 }] } },
      "POST /assessments/a-1/completion": { json: ASSESSMENT },
    });
    open(BASE);
    expect(await screen.findByText("SDS-1.2: 2 files")).toBeTruthy();
    const box = screen.getByLabelText<HTMLInputElement>("Complete the assessment without them.");
    expect(box.required).toBe(true);
    fireEvent.click(box);
    await accessible();
    click("Confirm with your passkey");
    await waitFor(() => { expect(calls.posts("/assessments/a-1/completion")).toHaveLength(1); });
    const sent = await signedWhatWasSent(calls, "/assessments/a-1/completion", {
      action: "requestCompletion",
      resourceType: "assessment",
      resourceId: "a-1",
    });
    expect(sent?.body).toMatchObject({ despiteUnreadEvidence: true });
  });
});
