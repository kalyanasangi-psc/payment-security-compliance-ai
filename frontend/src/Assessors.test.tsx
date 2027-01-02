import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { digest } from "./api/passkey";
import { ASSIGNED, ORG, REQUIREMENT } from "./test/core";
import { accessible, assertion, challenge, click, core, fill, open, passkeys } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const STANDING = {
  qualification: { text: "Sample assessor of SDS", verifiedUntil: "2027-06-30", sample: true },
  declarationText: "I am independent of this company.",
  declarationVersion: 1,
  assessmentVersionNo: 2,
  declaredAt: null as string | null,
  undecided: 0,
  missing: ["NO_DECLARATION"],
};
const SIGNED = {
  by: "assessor@firm.example.test",
  at: "2026-12-30T10:00:00Z",
  qualification: "Sample assessor of SDS",
  qualifiedUntil: "2027-06-30",
  sample: true,
  applies: true,
};
const report = (changes: object = {}) => ({
  json: {
    report: {
      reportId: "r-1",
      assessmentId: "a-1",
      assessmentVersionNo: 1,
      reportType: "compliance_gap_assessment",
      title: "Gap assessment",
      label: "internal_readiness",
      formats: ["pdf"],
      contentSha256: "ab".repeat(32),
      createdAt: "2026-12-28T10:00:00Z",
      createdBy: "manager@one.example.test",
      resultsChanged: false,
      earlierVersion: false,
      approval: { state: "none", by: null, at: null },
      mayRequestApproval: false,
      signOff: null,
      maySignOff: true,
      ...changes,
    },
    statement: "It is no certification.",
    content: { title: "Gap assessment", about: [], sections: [], limitations: [] },
  },
});
const note = (changes: object = {}) => ({
  noteId: "n-1",
  requirementId: "SDS-1.2",
  kind: "evidence_needed",
  text: "<b>Please</b> show the logs.",
  author: "assessor@firm.example.test",
  mine: false,
  createdAt: "2026-12-30T09:00:00Z",
  ...changes,
});
const requirement = () => ({
  status: REQUIREMENT,
  title: "Sample requirement",
  text: "Keys are reviewed.",
  procedures: [],
  proposals: [],
  rules: [],
  changes: [],
});
const NOTES = "/assessments/a-1/assessor-notes";
const notes = (...items: object[]) => ({ json: { items, nextCursor: null } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("access to single assessments", () => {
  it("records an interview without reading the evidence plan", async () => {
    const calls = core("external_assessor", {
      ...ASSIGNED,
      "GET /assessments/a-1/fieldwork": { json: { items: [], nextCursor: null } },
      "GET /assessments/a-1/requirements?limit=200": {
        json: {
          items: [REQUIREMENT, { ...REQUIREMENT, requirementId: "SDS-9", applicability: "not_applicable" }],
          nextCursor: null,
        },
      },
      [`GET /assessments/a-1/requirements/${REQUIREMENT.requirementId}`]: {
        json: { ...requirement(), procedures: [{ procedureId: "P.a", procedureTypes: ["interview"] }] },
      },
      "POST /assessments/a-1/fieldwork": { status: 201, json: { fieldworkId: "f-1" } },
    });
    open(`${BASE}/fieldwork`);
    await screen.findByRole("heading", { name: "Record an interview or observation" });
    expect(screen.queryByRole("option", { name: "SDS-9" })).toBeNull();
    fill("What it was", "interview");
    fill("Date", "2026-12-20");
    fill("Role of the person spoken to", "Developer");
    fill("What was said or seen", "Keys change yearly.");
    fill("Requirement", REQUIREMENT.requirementId);
    fireEvent.click(await screen.findByLabelText("P.a"));
    await accessible();
    click("Save the record");
    await screen.findByText("The record is saved.");
    expect(calls.posts("/assessments/a-1/fieldwork")[0]?.body).toMatchObject({
      procedures: [{ requirementId: REQUIREMENT.requirementId, procedureId: "P.a" }],
    });
    expect(calls.calls.some((c) => c.path.includes("evidence-plan"))).toBe(false);
  });

  it("shows only what is open to the assessor and asks for nothing else", async () => {
    const calls = core("external_assessor", ASSIGNED);
    open(BASE);
    const tabs = within(await screen.findByRole("navigation", { name: "Assessment" }));
    await screen.findByRole("heading", { level: 1, name: "Yearly check" });
    expect(tabs.getAllByRole("link").map((l) => l.textContent)).toEqual([
      "Overview",
      "Facts",
      "Scope",
      "Requirements",
      "Notes",
      "Evidence requests",
      "Interviews",
      "Shared evidence",
      "Search",
      "Gaps",
      "Reports",
    ]);
    expect(screen.queryByRole("link", { name: "Products and environments" })).toBeNull();
    expect(screen.queryByRole("link", { name: "Administration" })).toBeNull();
    await accessible();
    fireEvent.click(tabs.getByRole("link", { name: "Shared evidence" }));
    await screen.findByRole("heading", { level: 1, name: "Evidence shared with this assessment" });
    await waitFor(() => {
      expect(calls.calls.some((c) => c.path === "/assessments/a-1/shared-evidence")).toBe(true);
    });
    expect(calls.calls.some((c) => c.path === "/assessments/a-1/links")).toBe(false);
  });

  it("does not ask for the list of files on the scope screen", async () => {
    const calls = core("external_assessor", ASSIGNED);
    open(`${BASE}/scope`);
    await screen.findByRole("heading", { level: 1, name: "Scope" });
    await waitFor(() => {
      expect(calls.calls.some((c) => c.path === "/assessments/a-1/scope-decisions")).toBe(true);
    });
    expect(calls.calls.filter((c) => c.path.startsWith("/assessments/a-1/evidence-uploads"))).toEqual([]);
  });

  it("shows the text of shared evidence without its record", async () => {
    core("external_assessor", {
      ...ASSIGNED,
      "GET /evidence/records/ev-9/content?page=1": {
        json: { evidenceId: "ev-9", evidenceVersion: 1, page: 1, pages: 1, text: "Logs are kept." },
      },
      "GET /evidence/records/ev-9/scan-results": { json: { evidenceVersion: 1, reports: [] } },
    });
    open(`${BASE}/evidence/ev-9?page=1`);
    expect(await screen.findByText("Logs are kept.")).toBeTruthy();
    expect(await screen.findByText(/belongs to another assessment/)).toBeTruthy();
    expect(screen.queryByRole("alert")).toBeNull();
  });
});

describe("the sign-off", () => {
  it("needs the declaration, and then the passkey for exactly this report", async () => {
    passkeys();
    const calls = core("external_assessor", {
      ...ASSIGNED,
      ...challenge,
      "GET /reports/r-1": report(),
      "GET /assessments/a-1/assessor-standing": { json: STANDING },
      "PUT /assessments/a-1/independence-declaration": () => {
        calls.routes["GET /assessments/a-1/assessor-standing"] = {
          json: { ...STANDING, declaredAt: "2026-12-30T09:00:00Z", missing: [] },
        };
        return { json: {} };
      },
      "POST /reports/r-1/sign-off": () => {
        calls.routes["GET /reports/r-1"] = report({
          label: "qualified_assessor_reviewed",
          maySignOff: false,
          signOff: SIGNED,
        });
        return { status: 201, json: { signOffId: "s-1" } };
      },
    });
    open(`${BASE}/reports/r-1`);
    await screen.findByText("I am independent of this company.");
    expect(screen.queryByRole("form", { name: "Sign off these results" })).toBeNull();
    await accessible();
    fireEvent.click(screen.getByRole("checkbox", { name: "I declare this for this assessment" }));
    click("Declare independence");
    await screen.findByText(/I reviewed exactly the results/);
    expect(calls.calls.find((c) => c.method === "PUT")?.body).toEqual({ declarationVersion: 1, assessmentVersionNo: 2 });
    click("Confirm with your passkey");
    await screen.findByText(/Signed off by assessor@firm\.example\.test/);
    const sent = calls.posts("/reports/r-1/sign-off")[0];
    expect(sent?.body).toEqual({ contentSha256: "ab".repeat(32) });
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
    const subject = { action: "signOffReport", resourceType: "report", resourceId: "r-1" };
    expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({
      ...subject,
      resourceDigest: await digest(subject, sent?.body),
    });
    expect(screen.getByText("Qualified-assessor-reviewed report.")).toBeTruthy();
    expect(screen.getByText("The standard and the qualification are invented samples.")).toBeTruthy();
    await accessible();
  });

  it("says what is missing and offers no signature", async () => {
    core("external_assessor", {
      ...ASSIGNED,
      "GET /reports/r-1": report(),
      "GET /assessments/a-1/assessor-standing": {
        json: {
          ...STANDING,
          qualification: null,
          declaredAt: "2026-12-30T09:00:00Z",
          undecided: 3,
          missing: ["NOT_QUALIFIED", "OWN_EVIDENCE", "UNDECIDED_RESULTS"],
        },
      },
    });
    open(`${BASE}/reports/r-1`);
    expect(await screen.findByText(/no recorded qualification of yours/)).toBeTruthy();
    expect(screen.getByText(/You supplied evidence for this assessment/)).toBeTruthy();
    expect(screen.getByText("Requirements without a decided result: 3")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Confirm with your passkey" })).toBeNull();
  });

  it("no longer holds for changed results, and others see only the outcome", async () => {
    const calls = core("compliance_manager", {
      "GET /reports/r-1": report({ maySignOff: false, signOff: { ...SIGNED, applies: false } }),
    });
    open(`${BASE}/reports/r-1`);
    expect(await screen.findByText(/holds only for the results shown here/)).toBeTruthy();
    cleanup();
    calls.routes["GET /reports/r-1"] = report({ maySignOff: false });
    open(`${BASE}/reports/r-1`);
    await screen.findByRole("heading", { level: 1, name: "Gap assessment" });
    expect(screen.queryByRole("heading", { name: "Sign-off by a qualified assessor" })).toBeNull();
    expect(calls.calls.some((c) => c.path.endsWith("/assessor-standing"))).toBe(false);
  });
});

describe("notes", () => {
  it("are written on a requirement and shown as text", async () => {
    let all = [note()];
    const calls = core("external_assessor", {
      ...ASSIGNED,
      "GET /assessments/a-1/requirements/SDS-1.2": { json: requirement() },
      [`GET ${NOTES}?requirementId=SDS-1.2`]: () => notes(...all),
      [`POST ${NOTES}`]: () => {
        all = [note({ noteId: "n-2", kind: "observation", text: "Seen on site.", mine: true }), ...all];
        return { status: 201, json: { noteId: "n-2" } };
      },
    });
    open(`${BASE}/requirements/SDS-1.2`);
    expect(await screen.findByText("<b>Please</b> show the logs.")).toBeTruthy();
    fill("Kind of note", "observation");
    expect(screen.getByText(/An observation is no finding/)).toBeTruthy();
    fill("Note", " Seen on site. ");
    await accessible();
    click("Add the note");
    expect(await screen.findByText("Seen on site.")).toBeTruthy();
    expect(screen.getByText("The note is saved.")).toBeTruthy();
    expect(calls.posts(NOTES)[0]?.body).toEqual({ requirementId: "SDS-1.2", kind: "observation", text: "Seen on site." });
  });

  it("are listed for the whole assessment, and a notice leads to the requirement", async () => {
    core("compliance_manager", {
      [`GET ${NOTES}`]: notes(note()),
      "GET /notifications": notes({
        notificationId: "no-1",
        kind: "assessor_note",
        text: "There is a new note on a requirement",
        subjectKind: "assessor_note",
        subjectId: "n-1",
        assessmentId: "a-1",
        organizationId: ORG,
        requirementId: "SDS-1.2",
        createdAt: "2026-12-30T09:00:00Z",
        read: false,
      }),
    });
    open(`${BASE}/notes`);
    expect((await screen.findByRole("link", { name: "SDS-1.2" })).getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
    await accessible();
    cleanup();
    open("/notifications");
    const link = await screen.findByRole("link", { name: "There is a new note on a requirement" });
    expect(link.getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
  });

  it("can only be read by the others, and a manager writes comments", async () => {
    core("readonly_auditor", { "GET /assessments/a-1/requirements/SDS-1.2": { json: requirement() } });
    open(`${BASE}/requirements/SDS-1.2`);
    await screen.findByText("There are no notes on this requirement.");
    expect(screen.queryByRole("form", { name: "New note" })).toBeNull();
    cleanup();
    core("compliance_manager", { "GET /assessments/a-1/requirements/SDS-1.2": { json: requirement() } });
    open(`${BASE}/requirements/SDS-1.2`);
    await screen.findByRole("form", { name: "New note" });
    expect(screen.queryByLabelText("Kind of note")).toBeNull();
  });
});

describe("the invitation to single assessments", () => {
  it("is only for outside assessors and names the assessments", async () => {
    passkeys();
    const calls = core("org_admin", {
      ...challenge,
      "POST /memberships": { status: 201, json: { invitationId: "i-1" } },
      "GET /invitations": notes(),
    });
    open("/administration/people/invite");
    fireEvent.change(await screen.findByLabelText("Email address"), { target: { value: "a@firm.example.test" } });
    fill("Who is it?", "lab");
    expect(screen.queryByRole("radio", { name: "Only some assessments" })).toBeNull();
    fill("Who is it?", "external_assessor");
    fireEvent.click(screen.getByRole("checkbox", { name: "External assessor" }));
    fill("Last day of access", new Date(Date.now() + 30 * 86_400_000).toLocaleDateString("sv"));
    fireEvent.click(screen.getByRole("radio", { name: "Only some assessments" }));
    fireEvent.click(await screen.findByRole("checkbox", { name: "Yearly check (sds-1)" }));
    expect(screen.getByText(/to 1 chosen assessment only/)).toBeTruthy();
    await accessible();
    click("Confirm with your passkey");
    await waitFor(() => {
      expect(calls.posts("/memberships")).toHaveLength(1);
    });
    expect(calls.posts("/memberships")[0]?.body).toMatchObject({ scope: { assessmentIds: ["a-1"] } });
  });

  it("falls back to everything never silently: another role ends the limit in plain sight", async () => {
    core("org_admin");
    open("/administration/people/invite");
    await screen.findByLabelText("Email address");
    fill("Who is it?", "external_assessor");
    fireEvent.click(screen.getByRole("checkbox", { name: "External assessor" }));
    fireEvent.click(screen.getByRole("radio", { name: "Only some assessments" }));
    fireEvent.click(await screen.findByRole("checkbox", { name: "Yearly check (sds-1)" }));
    fireEvent.click(screen.getByRole("checkbox", { name: "Read-only auditor" }));
    expect(screen.queryByRole("radio", { name: "Only some assessments" })).toBeNull();
    expect(screen.getByText(/Choose how far the access goes/)).toBeTruthy();
  });

  it("says to how much the guest gets access", async () => {
    core("org_admin", {
      "GET /me/invitations": {
        json: [
          {
            invitationId: "i-1",
            tenantName: "Blue River",
            kind: "external_assessor",
            roles: ["external_assessor"],
            validTo: "2027-02-01T12:00:00Z",
            expiresAt: "2027-01-05T12:00:00Z",
            productCount: null,
            assessmentCount: 2,
          },
        ],
      },
    });
    open("/invitations");
    expect(await screen.findByText("2 assessments only")).toBeTruthy();
  });
});
