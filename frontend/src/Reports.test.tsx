import { cleanup, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { ORG } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const LIST = "/assessments/a-1/reports";
const REPORT = {
  reportId: "r-1",
  assessmentId: "a-1",
  assessmentVersionNo: 1,
  reportType: "compliance_gap_assessment",
  title: "Gap assessment",
  label: "internal_readiness",
  formats: ["pdf", "xlsx", "json"],
  contentSha256: "ab".repeat(32),
  createdAt: "2026-12-28T10:00:00Z",
  createdBy: "manager@one.example.test",
  resultsChanged: false,
  earlierVersion: false,
  approval: { state: "none", by: null as string | null, at: null as string | null },
  mayRequestApproval: true,
  signOff: null,
  maySignOff: false,
};
const CONTENT = {
  schemaVersion: "1.0",
  reportType: "compliance_gap_assessment",
  title: "Gap assessment",
  templateId: "sds-gap",
  createdAt: "2026-12-28T10:00:00Z",
  about: [{ name: "assessment", label: "Assessment", value: "Yearly check" }],
  sections: [
    {
      sectionId: "results",
      title: "Results of all requirements",
      notes: [],
      fields: [
        { name: "result", label: "Not satisfied", value: "1" },
        { name: "result", label: "Not assessed", value: "2" },
      ],
      table: {
        columns: [
          { name: "requirement", label: "Requirement" },
          { name: "result", label: "Result" },
        ],
        rows: [["SDS-1.2", "Waiting for acceptance"]],
      },
      items: [],
    },
    {
      sectionId: "findings",
      title: "Gaps",
      notes: ["No other gap is recorded."],
      fields: [],
      table: null,
      items: [
        {
          title: "SDS-1.2: Potential weakness",
          fields: [{ name: "rationale", label: "Rationale", value: "<img src=x onerror=alert(1)> missing" }],
        },
      ],
    },
  ],
  limitations: ["2 requirement(s) have not been assessed."],
};
const STATEMENT = "This report shows internal readiness. It is no certification and no official assessment result.";
const list = (mayCreate: boolean, ...items: object[]) => ({
  [`GET ${LIST}`]: { json: { items, nextCursor: null, mayCreate } },
});
const detail = (changes: object = {}) => ({
  "GET /reports/r-1": { json: { report: { ...REPORT, ...changes }, statement: STATEMENT, content: CONTENT } },
});
const refused = (code: string, status: number) => ({ status, json: { code, title: "Refused", status } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("reports", () => {
  it("creates one and opens it", async () => {
    const calls = core("compliance_manager", {
      ...list(true),
      ...detail(),
      [`POST ${LIST}`]: { status: 201, json: { reportId: "r-1" } },
    });
    open(`${BASE}/reports`);
    await screen.findByText("There are no reports yet.");
    await accessible();
    fill("Kind of report", "compliance_gap_assessment");
    click("Create report");
    await screen.findByRole("heading", { level: 1, name: "Gap assessment" });
    expect(calls.posts(LIST)[0]?.body).toEqual({ reportType: "compliance_gap_assessment" });
  });

  it("says which are out of date and which wait", async () => {
    core("readonly_auditor", {
      ...list(
        false,
        { ...REPORT, resultsChanged: true, approval: { state: "pending", by: null, at: null } },
        { ...REPORT, reportId: "r-2", title: "Scope", label: "customer_reviewed", earlierVersion: true, resultsChanged: true },
        { ...REPORT, reportId: "r-3", title: "Remediation plan" },
      ),
    });
    open(`${BASE}/reports`);
    expect((await screen.findByRole("link", { name: "Gap assessment" })).getAttribute("href")).toBe(`${BASE}/reports/r-1`);
    expect(screen.getByText("Changed")).toBeTruthy();
    expect(screen.getByText("Unchanged")).toBeTruthy();
    expect(screen.getByText("The assessment has a newer version")).toBeTruthy();
    expect(screen.getByText("Waiting for a review")).toBeTruthy();
    expect(screen.getByText("Customer-reviewed report")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Create report" })).toBeNull();
    await accessible();
  });

  it("says why none was created", async () => {
    core("product_owner", { ...list(true), [`POST ${LIST}`]: refused("REPORT_LIMIT", 429) });
    open(`${BASE}/reports`);
    await screen.findByText("There are no reports yet.");
    fill("Kind of report", "scope_assessment");
    click("Create report");
    expect((await screen.findByRole("alert")).textContent).toContain("Too many reports");
  });

  it("shows failures and roles without reports", async () => {
    core("compliance_manager", { [`GET ${LIST}`]: { status: 500 } });
    open(`${BASE}/reports`);
    await screen.findByRole("button", { name: "Try again" });
    cleanup();
    const calls = core("evidence_contributor");
    open(`${BASE}/reports`);
    await screen.findByText("Your role does not see reports.");
    expect(calls.calls.some((c) => c.path === LIST)).toBe(false);
  });
});

describe("a report", () => {
  it("shows label, statement, content as text and downloads", async () => {
    core("compliance_manager", detail());
    open(`${BASE}/reports/r-1`);
    await screen.findByRole("heading", { level: 1, name: "Gap assessment" });
    expect(screen.getByText("Internal readiness assessment.")).toBeTruthy();
    expect(screen.getByText(STATEMENT, { exact: false })).toBeTruthy();
    expect(screen.getByRole("rowheader", { name: "SDS-1.2" })).toBeTruthy();
    expect(screen.getByRole("cell", { name: "Waiting for acceptance" })).toBeTruthy();
    expect(screen.getByText("<img src=x onerror=alert(1)> missing")).toBeTruthy();
    expect(document.querySelector("img")).toBeNull();
    expect(screen.getByText("2 requirement(s) have not been assessed.")).toBeTruthy();
    for (const [name, format] of [["PDF", "pdf"], ["Excel", "xlsx"], ["JSON", "json"]] as const) {
      const link = screen.getByRole("link", { name: `Download ${name}` });
      expect(link.getAttribute("href")).toBe(`/api/v1/reports/r-1/content?format=${format}`);
      expect(link.hasAttribute("download")).toBe(true);
    }
    expect(screen.queryByText(/have changed since/)).toBeNull();
    await accessible();
  });

  it("asks for a review once", async () => {
    const path = "/reports/r-1/approval-requests";
    const calls = core("compliance_manager", {
      ...detail(),
      [`POST ${path}`]: { status: 202, json: { reviewId: "rv-1" } },
    });
    open(`${BASE}/reports/r-1`);
    await screen.findByText("Nobody has reviewed this report yet.");
    Object.assign(calls.routes, detail({ approval: { state: "pending", by: null, at: null }, mayRequestApproval: false }));
    click("Ask for a review");
    await screen.findByText("The review was asked for.");
    expect(screen.queryByRole("button", { name: "Ask for a review" })).toBeNull();
    expect(calls.posts(path)).toHaveLength(1);
  });

  it("says that it is out of date, rejected or approved", async () => {
    core("compliance_manager", detail({ resultsChanged: true, approval: { state: "rejected", by: null, at: null } }));
    open(`${BASE}/reports/r-1`);
    await screen.findByText(/The results have changed since this report was created/);
    expect(screen.getByText("A reviewer rejected this report.")).toBeTruthy();
    cleanup();
    core(
      "readonly_auditor",
      detail({
        label: "customer_reviewed",
        mayRequestApproval: false,
        approval: { state: "approved", by: "second@one.example.test", at: "2026-12-28T11:00:00Z" },
      }),
    );
    open(`${BASE}/reports/r-1`);
    await screen.findByText(/Approved by second@one\.example\.test/);
    expect(screen.getByText("Customer-reviewed report.")).toBeTruthy();
    await accessible();
  });

  it("hides what others may not see", async () => {
    core("compliance_manager", { "GET /reports/r-1": { status: 404 } });
    open(`${BASE}/reports/r-1`);
    await waitFor(() => {
      expect(screen.getByRole("alert").textContent).toContain("no access");
    });
  });
});
