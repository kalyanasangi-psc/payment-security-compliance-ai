import { cleanup, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { ORG } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const HOME = `/organizations/${ORG}/assessments/a-1`;
const SEARCH = "POST /evidence/search";

function hit(changes: object = {}) {
  return {
    organizationId: ORG,
    assessmentId: "a-1",
    assessmentName: "Yearly check",
    evidenceId: "ev-1",
    evidenceVersion: 1,
    fileName: "key-review.pdf",
    page: 3,
    text: "The yearly key review was performed.",
    receivedAt: "2026-12-29T10:00:00Z",
    ...changes,
  };
}
const found = (...items: object[]) => ({ json: { items, notSearchable: 0 } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("Searching evidence", () => {
  it("searches all assessments and leads to the page", async () => {
    const calls = core("internal_assessor", { [SEARCH]: found(hit()) });
    open("/search");
    await screen.findByRole("heading", { name: "Search evidence" });
    fill("Words", " key review ");
    click("Search");
    const link = await screen.findByRole("link", { name: "key-review.pdf, page 3" });
    expect(link.getAttribute("href")).toBe(`${HOME}/evidence/ev-1?page=3`);
    expect(screen.getByText(/^Yearly check, received/)).toBeTruthy();
    expect(calls.posts("/evidence/search").map((c) => c.body)).toEqual([{ query: "key review" }]);
    // What somebody looks for appears in no address.
    expect(calls.calls.some((c) => c.path.includes("review"))).toBe(false);
    expect(window.location.search).toBe("");
    await accessible();
  });

  it("shows text of a file as plain text", async () => {
    const text = '<img src=x onerror="alert(1)"> [link](https://evil.example.test)';
    core("internal_assessor", { [SEARCH]: found(hit({ text })) });
    open("/search");
    await screen.findByRole("heading", { name: "Search evidence" });
    fill("Words", "x");
    click("Search");
    expect(await screen.findByText(text)).toBeTruthy();
    expect(document.querySelector("img, main a[href^='http']")).toBeNull();
  });

  it("says that nothing found proves nothing, and what was not searched", async () => {
    core("internal_assessor", { [SEARCH]: { json: { items: [], notSearchable: 2 } } });
    open("/search");
    await screen.findByRole("heading", { name: "Search evidence" });
    fill("Words", "firewall");
    click("Search");
    expect(await screen.findByText(/Nothing was found for “firewall”. That does not mean/)).toBeTruthy();
    expect(screen.getByText(/2 files were not searched/)).toBeTruthy();
  });

  it("is limited to the assessment inside one", async () => {
    const calls = core("internal_assessor", { [SEARCH]: found(hit()) });
    open(`${HOME}/search`);
    await screen.findByRole("heading", { name: "Search" });
    fill("Words", "key");
    click("Search");
    await screen.findByRole("link", { name: "key-review.pdf, page 3" });
    expect(calls.posts("/evidence/search")[0]?.body).toEqual({ assessmentId: "a-1", query: "key" });
  });

  it("opens the record at the page that was found", async () => {
    core("internal_assessor", {
      "GET /evidence/records/ev-1/content?page=3": { json: { page: 3, pages: 4, text: "Third page." } },
    });
    open(`${HOME}/evidence/ev-1?page=3`);
    expect(await screen.findByText("Third page.")).toBeTruthy();
    expect(screen.getByText("Page 3 of 4")).toBeTruthy();
  });

  it("shows a failure", async () => {
    core("internal_assessor", {
      [SEARCH]: { status: 429, json: { code: "TOO_MANY_REQUESTS", title: "x", detail: "Too many requests in this minute" } },
    });
    open("/search");
    await screen.findByRole("heading", { name: "Search evidence" });
    fill("Words", "key");
    click("Search");
    expect((await screen.findByRole("alert")).textContent).toContain("Too many requests in this minute");
  });
});

describe("Searching guidance", () => {
  const PATH = "POST /assessments/a-1/knowledge/search";
  const section = {
    ref: "SDS-GUIDE-KEY:review",
    documentTitle: "Key review guide",
    documentVersion: "1.0.0",
    source: "Invented",
    heading: "How often",
    text: "Once a year.",
  };
  const answer = (available: boolean, items: object[]) => ({
    json: { packId: "sds-1", packVersion: "0.5.0", available, items },
  });

  it("is all that somebody without access to evidence can search", async () => {
    const calls = core("readonly_auditor", { [PATH]: answer(true, [section]) });
    open(`${HOME}/search`);
    await screen.findByRole("heading", { name: "Search" });
    expect(screen.queryByLabelText("Search in")).toBeNull();
    expect(screen.queryByRole("link", { name: "Search evidence" })).toBeNull();
    fill("Words", "review");
    click("Search");
    expect(await screen.findByRole("heading", { name: "How often" })).toBeTruthy();
    expect(screen.getByText(/explains requirements and is no evidence/)).toBeTruthy();
    expect(calls.posts("/evidence/search")).toEqual([]);
    await accessible();
  });

  it("says when the licence does not permit it", async () => {
    core("internal_assessor", { [PATH]: answer(false, []) });
    open(`${HOME}/search`);
    await screen.findByRole("heading", { name: "Search" });
    fill("Search in", "guidance");
    fill("Words", "review");
    click("Search");
    expect(await screen.findByText(/licence of this compliance pack does not permit/)).toBeTruthy();
    expect(screen.queryByText(/Nothing was found/)).toBeNull();
  });
});

describe("Usage and limits", () => {
  const usage = {
    json: {
      limits: [
        { quota: "ai_cost", used: 20_000_000, limit: 25_000_000, resetsAt: "2027-01-01T00:00:00Z" },
        { quota: "ai_runs", used: 0, limit: 3, resetsAt: null },
        { quota: "storage", used: 1_572_864, limit: 10_737_418_240, resetsAt: null },
        { quota: "assessments", used: 50, limit: 50, resetsAt: null },
      ],
      requestsPerMinutePerson: 600,
      requestsPerMinuteCompany: 3000,
      months: [{ month: "2026-12", aiCostMicros: 1_250_000, aiTokens: 12345, evidenceBytes: 512, assessments: 4 }],
    },
  };

  it("shows what is used, the limit and what it means", async () => {
    core("compliance_manager", { "GET /usage": usage });
    open("/administration/usage");
    const row = async (name: string) => (await screen.findByRole("row", { name: new RegExp(`^${name}`) })).textContent;
    expect(await row("AI cost this month")).toContain("$20.00$25.00Nearly reached");
    expect(await row("AI runs at the same time")).toContain("03Within the limit");
    expect(await row("Stored evidence")).toContain("1.5 MB10 GB");
    expect(await row("Open assessments")).toContain("5050Limit reached");
    expect(await row("2026-12")).toContain("$1.25");
    expect(screen.getByText(/can still be read, reviewed and reported/)).toBeTruthy();
    await accessible();
  });

  it("is not offered to others", async () => {
    core("security_manager", { "GET /audit-events": { json: { items: [], nextCursor: null } } });
    open("/administration");
    await screen.findByRole("heading", { name: "Activity log" });
    expect(screen.queryByRole("link", { name: "Usage and limits" })).toBeNull();
  });

  it("is where a notice about a limit leads", async () => {
    const notice = {
      notificationId: "n-1",
      kind: "limit_near",
      text: "Your company has used 80% of a limit",
      subjectKind: "quota",
      subjectId: "q-1",
      assessmentId: null,
      organizationId: null,
      requirementId: null,
      createdAt: "2026-12-29T10:00:00Z",
      read: true,
    };
    core("org_admin", { "GET /notifications": { json: { items: [notice], nextCursor: null } }, "GET /usage": usage });
    open("/notifications");
    const link = await screen.findByRole("link", { name: notice.text });
    link.click();
    await waitFor(() => {
      expect(window.location.pathname).toBe("/administration/usage");
    });
  });
});
