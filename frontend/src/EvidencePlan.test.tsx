import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { COVERAGE, ORG } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const ENTRY = {
  evidencePlanEntryId: "pe-1", standard: "Sample standard 0.1.0", requirementId: "SDS-1.1", procedureId: "SDS-1.1.a",
  definitionId: "SDS-E-1", evidenceType: "policy_document", sources: ["document"], targetComponentTypes: ["application"],
  targetComponent: null, ownerUserId: null, methods: ["manual_upload", "interview"], frequency: "yearly", coverage: null,
  validityDays: 365, reviewRequired: true, reviewerRole: "internal_assessor",
  unknown: ["target_component", "owner", "coverage"], state: "planned", etag: '"1"',
};
const OTHER = { ...ENTRY, evidencePlanEntryId: "pe-2", requirementId: "SDS-1.2", procedureId: "SDS-1.2.a", unknown: [] };
const PLAN = "/assessments/a-1/evidence-plan?state=planned";
const list = (...items: object[]) => ({ json: { planned: true, items, nextCursor: null } });
const OWNERS = {
  "GET /assessments/a-1/evidence-request-owners": { json: { items: [{ userId: "u-7", email: "owner@one.example.test" }] } },
};
const RECORD = {
  fieldworkId: "f-1", method: "interview", heldOn: "2026-12-20", role: "Head of operations", summary: "Keys change yearly.",
  procedures: [{ requirementId: "SDS-1.1", procedureId: "SDS-1.1.a" }], recordedBy: "assessor@one.example.test", mine: true,
  createdAt: "2026-12-21T10:00:00Z", replaces: null, replacedBy: null, withdrawnAt: null, withdrawalReason: null,
};
const DRAFT = {
  draftId: "d-1", assessmentId: "a-1", label: "Draft — not evidence", kind: "policy", title: "Key policy",
  content: "# Keys\n<img src=x onerror=alert(1)>", requirementIds: ["SDS-1.1"], createdBy: null, mine: true,
  createdAt: "2026-12-21T10:00:00Z", replaces: null, replacedBy: null,
};
const page = (...items: object[]) => ({ json: { items, nextCursor: null } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("evidence plan", () => {
  it("says what is unknown and lets a manager name owner and component", async () => {
    const calls = core("compliance_manager", {
      ...OWNERS, [`GET ${PLAN}`]: list(ENTRY), "POST /evidence-plan-entries/pe-1/assignment": { json: ENTRY },
    });
    open(`${BASE}/plan`);
    const entry = within(await screen.findByRole("list", { name: "Entries of the plan" }));
    expect(entry.getByText("All attributes (3 unknown)")).toBeTruthy();
    expect(entry.getByText("365 days")).toBeTruthy();
    expect(entry.getByText("Uploaded file, Interview")).toBeTruthy();
    expect(entry.getByText("Yes: Internal assessor")).toBeTruthy();
    expect(entry.getAllByText("Unknown").length).toBe(3);
    expect(entry.getByText(/SDS-E-1/)).toBeTruthy();
    await accessible();
    click("Name owner or component of SDS-1.1, procedure SDS-1.1.a, SDS-E-1");
    expect(document.activeElement?.textContent).toBe("SDS-1.1, procedure SDS-1.1.a, SDS-E-1");
    fill("Owner", "u-7");
    fill("Component", " shop ");
    await accessible();
    click("Save");
    await waitFor(() => {
      expect(screen.queryByRole("button", { name: "Save" })).toBeNull();
    });
    const sent = calls.posts("/evidence-plan-entries/pe-1/assignment")[0];
    expect(sent?.body).toEqual({ ownerUserId: "u-7", targetComponent: "shop" });
    expect(sent?.headers.get("If-Match")).toBe('"1"');
  });

  it("tells a missing plan from an empty list, and others only read", async () => {
    core("internal_assessor", { [`GET ${PLAN}`]: { json: { planned: false, items: [], nextCursor: null } } });
    open(`${BASE}/plan`);
    expect(await screen.findByText(/The plan is made when/)).toBeTruthy();
    cleanup();
    core("internal_assessor", {
      [`GET ${PLAN}`]: list(ENTRY), "GET /assessments/a-1/evidence-plan": list({ ...ENTRY, state: "cancelled" }),
    });
    open(`${BASE}/plan`);
    await screen.findByText("All attributes (3 unknown)");
    expect(screen.queryByRole("button", { name: /Name owner/ })).toBeNull();
    fill("Show", "");
    expect(await screen.findByText(/cancelled: does not apply/)).toBeTruthy();
  });
});

describe("interviews and observations", () => {
  it("records one for procedures of the plan", async () => {
    const calls = core("internal_assessor", {
      "GET /assessments/a-1/fieldwork": page(),
      [`GET ${PLAN}&limit=200`]: list(ENTRY, { ...ENTRY, evidencePlanEntryId: "pe-3" }, OTHER),
      "POST /assessments/a-1/fieldwork": { status: 201, json: { fieldworkId: "f-2" } },
    });
    open(`${BASE}/fieldwork`);
    await screen.findByText("No interview or observation has been recorded.");
    await screen.findByRole("heading", { name: "Record an interview or observation" });
    fill("What it was", "observation");
    fill("Date", "2026-12-20");
    fill("What was watched", "Change of a key");
    fill("What was said or seen", "Two people were present.");
    click("Save the record"); // no procedure yet
    expect(calls.posts("/assessments/a-1/fieldwork")).toEqual([]);
    fill("Requirement", "SDS-1.1");
    fireEvent.click(screen.getByLabelText("SDS-1.1.a"));
    fill("Requirement", "SDS-1.2");
    fireEvent.click(screen.getByLabelText("SDS-1.2.a"));
    expect(screen.getByText("Chosen: SDS-1.1 (SDS-1.1.a), SDS-1.2 (SDS-1.2.a)")).toBeTruthy();
    await accessible();
    click("Save the record");
    expect(await screen.findByText("The record is saved.")).toBeTruthy();
    expect(calls.posts("/assessments/a-1/fieldwork")[0]?.body).toEqual({
      method: "observation", heldOn: "2026-12-20", role: "Change of a key", summary: "Two people were present.",
      procedures: [
        { requirementId: "SDS-1.1", procedureId: "SDS-1.1.a" },
        { requirementId: "SDS-1.2", procedureId: "SDS-1.2.a" },
      ],
    });
  });

  it("corrects a record by a new one, and only assessors do", async () => {
    const calls = core("internal_assessor", {
      "GET /assessments/a-1/fieldwork": page(RECORD, { ...RECORD, fieldworkId: "f-0", replacedBy: "f-1" }),
      [`GET ${PLAN}&limit=200`]: list(ENTRY),
      "POST /assessments/a-1/fieldwork": { status: 201, json: { fieldworkId: "f-2" } },
    });
    open(`${BASE}/fieldwork`);
    expect(await screen.findByText(/replaced by a correction, does not count/)).toBeTruthy();
    click(/^Correct the interview/);
    await screen.findByRole("heading", { name: "Correct a record" });
    fill("What was said or seen", "Keys change every two years.");
    click("Save the record");
    await screen.findByText("The record is saved.");
    expect(calls.posts("/assessments/a-1/fieldwork")[0]?.body).toMatchObject({
      method: "interview", summary: "Keys change every two years.", replaces: "f-1",
    });
    cleanup();
    const read = core("product_owner", { "GET /assessments/a-1/fieldwork": page(RECORD) });
    open(`${BASE}/fieldwork`);
    await screen.findByText("Keys change yearly.");
    expect(screen.queryByRole("button", { name: /Correct|Save/ })).toBeNull();
    expect(read.calls.some((c) => c.path.includes("evidence-plan"))).toBe(false);
  });
});

describe("withdrawing a record", () => {
  it("needs a reason, and only its author sees the button", async () => {
    const calls = core("internal_assessor", {
      "GET /assessments/a-1/fieldwork": page(
        RECORD,
        { ...RECORD, fieldworkId: "f-2", role: "Developer", mine: false },
        { ...RECORD, fieldworkId: "f-3", role: "Driver", withdrawnAt: "2026-12-22T10:00:00Z", withdrawalReason: "Wrong company" },
      ),
      [`GET ${PLAN}&limit=200`]: list(ENTRY),
      "POST /fieldwork/f-1/withdrawal": { json: { fieldworkId: "f-1" } },
    });
    open(`${BASE}/fieldwork`);
    expect(await screen.findByText("Why it was withdrawn: Wrong company")).toBeTruthy();
    expect(screen.getByText(/withdrawn, does not count/)).toBeTruthy();
    expect(screen.getAllByRole("button", { name: /^(Correct|Withdraw) the/ }).length).toBe(2);
    click(/^Withdraw the interview/);
    fill("Why it is withdrawn", " Wrong day ");
    await accessible();
    click("Withdraw the record");
    expect(await screen.findByText("The record is withdrawn.")).toBeTruthy();
    expect(calls.posts("/fieldwork/f-1/withdrawal")[0]?.body).toEqual({ reason: "Wrong day" });
  });
});

describe("drafts", () => {
  it("are written by those who read them", async () => {
    core("org_admin", {});
    open(BASE);
    await screen.findByRole("link", { name: "Evidence plan" });
    expect(screen.queryByRole("link", { name: "Drafts" })).toBeNull();
  });

  it("are marked everywhere and shown as plain text", async () => {
    core("compliance_manager", { "GET /assessments/a-1/drafts": page(DRAFT), "GET /drafts/d-1": { json: DRAFT } });
    open(`${BASE}/drafts`);
    fireEvent.click(await screen.findByRole("link", { name: "Key policy" }));
    await screen.findByRole("heading", { level: 1, name: "Key policy" });
    expect(screen.getByText("Draft — not evidence.")).toBeTruthy();
    expect(screen.getByLabelText("Text of the draft").textContent).toBe(DRAFT.content);
    expect(document.querySelector("img")).toBeNull();
    expect(screen.getByRole("link", { name: "Download as text" }).getAttribute("href")).toBe("/api/v1/drafts/d-1/file");
    await accessible();
  });

  it("keep what is written while the outline is on its way", async () => {
    core("compliance_manager", {
      "GET /assessments/a-1/draft-outline?kind=policy": { json: { label: DRAFT.label, kind: "policy", content: "# Outline" } },
    });
    const answer = globalThis.fetch;
    let arrives: (() => void) | undefined;
    vi.stubGlobal("fetch", async (...args: Parameters<typeof fetch>) => {
      const response = await answer(...args);
      if (JSON.stringify(args[0]).includes("draft-outline")) await new Promise<void>((done) => { arrives = done; });
      return response;
    });
    open(`${BASE}/drafts/new`);
    await screen.findByRole("heading", { level: 1, name: "New draft" });
    fill("Kind of document", "policy");
    click("Start from what is recorded");
    fill("Text", "My own words");
    await waitFor(() => {
      expect(arrives).toBeDefined();
    });
    arrives?.();
    await new Promise((done) => setTimeout(done, 50));
    expect(screen.queryByDisplayValue("# Outline")).toBeNull();
    expect(screen.getByDisplayValue("My own words")).toBeTruthy();
  });

  it("start from what is recorded, and a newer one replaces the last", async () => {
    const calls = core("compliance_manager", {
      "GET /assessments/a-1/draft-outline?kind=policy": { json: { label: DRAFT.label, kind: "policy", content: "# Outline" } },
      "POST /assessments/a-1/drafts": { status: 201, json: { draftId: "d-1" } },
      "GET /drafts/d-1": { json: DRAFT },
    });
    open(`${BASE}/drafts/new`);
    await screen.findByRole("heading", { level: 1, name: "New draft" });
    fill("Kind of document", "policy");
    fill("Title", "Key policy");
    click("Start from what is recorded");
    expect(await screen.findByDisplayValue("# Outline")).toBeTruthy();
    await accessible();
    click("Save the draft");
    await screen.findByRole("heading", { level: 1, name: "Key policy" });
    expect(calls.posts("/assessments/a-1/drafts")[0]?.body).toEqual({ kind: "policy", title: "Key policy", content: "# Outline" });
    fireEvent.click(screen.getByRole("link", { name: "Write a newer one" }));
    await screen.findByRole("heading", { level: 1, name: "Newer draft" });
    fill("Text", "# Keys, again");
    click("Save the draft");
    await waitFor(() => {
      expect(calls.posts("/assessments/a-1/drafts")[1]?.body).toEqual({
        kind: "policy", title: "Key policy", content: "# Keys, again", replaces: "d-1", requirementIds: ["SDS-1.1"],
      });
    });
  });
});

describe("coverage", () => {
  it("shows all counters, and says when something is not known yet", async () => {
    core("compliance_manager", {
      "GET /assessments/a-1/coverage": { json: { ...COVERAGE, requiredInterviews: 3, heldInterviews: 0 } },
    });
    open(BASE);
    const value = async (name: string) => (await screen.findByText(name)).nextElementSibling?.textContent;
    expect(await value("Evidence planned")).toBe("Not known yet");
    expect(await value("Interviews needed")).toBe("3");
    expect(await value("Interviews held")).toBe("0");
    expect(await value("Open reviews")).toBe("4");
  });
});
