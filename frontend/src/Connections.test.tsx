import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { digest } from "./api/passkey";
import { ORG, RECORD, REQUIREMENT, uploaded } from "./test/core";
import { accessible, assertion, challenge, click, core, fill, open, passkeys } from "./test/page";

const PROVIDERS = {
  json: {
    items: [
      {
        provider: "github",
        title: "GitHub",
        address: "https://api.github.com",
        practiceAddress: "http://127.0.0.1:8091",
        capabilities: [
          {
            capability: "github.branch_protection",
            title: "Branch protection",
            description: "Which rules protect the main branch",
            scanResult: false,
          },
        ],
      },
      { provider: "jenkins", title: "Jenkins", address: null, practiceAddress: null, capabilities: [] },
    ],
  },
};
const connection = (changes: object = {}) => ({
  connectionId: "c-1",
  productId: "p-1",
  environmentId: "e-1",
  name: "Payments code",
  provider: "github",
  baseUrl: "http://127.0.0.1:8091",
  resource: "demo-shop/payments",
  practice: true,
  status: "verified",
  paused: false,
  lastError: null,
  verifiedAt: new Date().toISOString(),
  createdByMe: false,
  createdAt: "2026-12-29T10:00:00Z",
  ...changes,
});
const plan = (changes: object = {}) => ({
  planId: "pl-1",
  assessmentId: "a-1",
  capability: "github.branch_protection",
  requirementIds: ["SDS-1.2"],
  schedule: "daily",
  nextDueAt: "2026-12-30T10:00:00Z",
  evidenceId: "ev-1",
  lastSuccessAt: new Date().toISOString(),
  ...changes,
});
const job = (changes: object = {}) => ({
  jobId: "j-1",
  planId: "pl-1",
  capability: "github.branch_protection",
  scheduled: false,
  status: "succeeded",
  error: null,
  notRead: 0,
  unchanged: false,
  createdAt: "2026-12-29T10:00:00Z",
  finishedAt: "2026-12-29T10:00:05Z",
  ...changes,
});
const items = (...all: object[]) => ({ json: { items: all, nextCursor: null } });
const list = (...all: object[]) => ({ json: all });
const PAGE = `/organizations/${ORG}/products/p-1/connections`;
const LIST = "GET /connections?productId=p-1";

function portal(role: string, routes: Parameters<typeof core>[1] = {}) {
  return core(role, {
    [LIST]: list(connection()),
    "GET /connection-providers": PROVIDERS,
    "GET /connections/c-1/plans": items(plan()),
    "GET /connections/c-1/jobs?limit=5": items(job()),
    [`GET /assessments?organizationId=${ORG}&limit=200`]: items(
      { assessmentId: "a-1", environmentId: "e-1", name: "Yearly check", packs: [], immutable: false },
      { assessmentId: "a-2", environmentId: "e-9", name: "Other product", packs: [], immutable: false },
      { assessmentId: "a-3", environmentId: "e-1", name: "Closed", packs: [], immutable: true },
    ),
    ...routes,
  });
}

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("connections", () => {
  it("connects a system with a passkey that does not cover the token", async () => {
    let made = false;
    const calls = portal("security_manager", {
      [LIST]: () => (made ? list(connection({ status: "pending_verification", verifiedAt: null })) : list()),
      ...challenge,
      "POST /connections": () => {
        made = true;
        return { status: 201, json: connection() };
      },
    });
    passkeys();
    open(`/organizations/${ORG}/products`);
    fireEvent.click(await screen.findByRole("link", { name: "Connections of Checkout" }));
    expect(await screen.findByText("Nothing is connected yet.")).toBeTruthy();
    click("Connect a system");
    fireEvent.change(await screen.findByLabelText("Environment"), { target: { value: "e-1" } });
    fill("System", "github");
    fireEvent.click(screen.getByLabelText("Use the practice system with invented data"));
    fill("Name for this connection", "Payments code");
    fill("Repository", "demo-shop/payments");
    const token = screen.getByLabelText<HTMLInputElement>("Access token");
    expect(token.type).toBe("password");
    fill("Access token", "synthetic-token-1");
    await accessible();
    click("Confirm with your passkey");
    expect(await screen.findByText("Not checked yet")).toBeTruthy();
    const sent = calls.posts("/connections")[0];
    const { credential, ...covered } = sent?.body as Record<string, string>;
    expect(credential).toBe("synthetic-token-1");
    expect(covered).toEqual({
      environmentId: "e-1",
      name: "Payments code",
      provider: "github",
      baseUrl: "http://127.0.0.1:8091",
      resource: "demo-shop/payments",
    });
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
    const subject = { action: "createConnection", resourceType: "connection", resourceId: "new" };
    expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({
      ...subject,
      resourceDigest: await digest(subject, covered),
    });
    // The token is nowhere on the page any more.
    expect(document.body.innerHTML).not.toContain("synthetic-token-1");
  });

  it("asks for the address of a Jenkins server", async () => {
    portal("org_admin", { [LIST]: list() });
    passkeys();
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "Connect a system" }));
    fireEvent.change(await screen.findByLabelText("System"), { target: { value: "jenkins" } });
    expect(screen.getByLabelText("Address").getAttribute("type")).toBe("url");
    expect(screen.getByLabelText("User name and API token")).toBeTruthy();
    expect(screen.queryByLabelText(/practice system/)).toBeNull();
  });

  it("shows what is collected and collects", async () => {
    let started = false;
    const calls = portal("product_owner", {
      "GET /connections/c-1/jobs?limit=5": () =>
        started
          ? items(job({ jobId: "j-2", status: "queued", finishedAt: null }), job())
          : items(job({ notRead: 2 }), job({ jobId: "j-0", unchanged: true, scheduled: true })),
      "POST /connections/c-1/plans/pl-1/jobs": () => {
        started = true;
        return { status: 202, json: { jobId: "j-2", status: "queued" } };
      },
      "DELETE /connections/c-1/plans/pl-1": { status: 204 },
    });
    open(PAGE);
    const panel = within(await screen.findByRole("region", { name: "Payments code" }));
    expect(panel.getByText("Works, checked today")).toBeTruthy();
    expect(panel.getByText("GitHub (practice system with invented data)")).toBeTruthy();
    // A part that could not be read is not called missing.
    expect(await panel.findByText(/2 parts could not be read. That does not mean that something is missing/)).toBeTruthy();
    expect(panel.getByText("Branch protection: Nothing has changed")).toBeTruthy();
    expect((await panel.findByRole("link", { name: /^Show the evidence/ })).getAttribute("href")).toBe(
      `/organizations/${ORG}/assessments/a-1/evidence/ev-1`,
    );
    // A product owner collects but does not manage the connection.
    expect(panel.queryByRole("button", { name: /^(Pause|Delete|Check)/ })).toBeNull();
    await accessible();
    fireEvent.click(panel.getByRole("button", { name: "Collect now: Branch protection for SDS-1.2" }));
    expect(await panel.findByText("Branch protection: Waiting")).toBeTruthy();
    expect(panel.queryByRole("button", { name: /^Collect now/ })).toBeNull();
    fireEvent.click(panel.getByRole("button", { name: /^Stop collecting/ }));
    await waitFor(() => {
      expect(calls.calls.some((c) => c.method === "DELETE")).toBe(true);
    });
  });

  it("plans a collection for an open assessment of the product", async () => {
    const calls = portal("compliance_manager", {
      "GET /connections/c-1/plans": items(),
      "PUT /connections/c-1/plans": { json: plan() },
    });
    open(PAGE);
    fireEvent.click(await screen.findByRole("button", { name: "Choose what to collect: Payments code" }));
    const assessment = await screen.findByLabelText<HTMLSelectElement>("Assessment");
    expect([...assessment.options].map((o) => o.text)).toEqual(["Choose…", "Yearly check"]);
    fill("What to read", "github.branch_protection");
    fill("Assessment", "a-1");
    fireEvent.click(await screen.findByLabelText(`SDS-1.2 ${REQUIREMENT.title}`));
    fill("How often", "weekly");
    await accessible();
    click("Save");
    await waitFor(() => {
      expect(calls.calls.find((c) => c.method === "PUT")?.body).toEqual({
        assessmentId: "a-1",
        capability: "github.branch_protection",
        requirementIds: ["SDS-1.2"],
        schedule: "weekly",
      });
    });
  });

  it("explains a paused connection, continues and deletes it", async () => {
    let paused = true;
    let deleted = false;
    const calls = portal("org_admin", {
      "GET /connections": () => (deleted ? list() : list(connection({ paused, lastError: "access_refused" }))),
      "GET /connections/c-1/jobs?limit=5": items(job({ status: "failed", error: "rate_limited", capability: null })),
      "PUT /connections/c-1/pause": () => {
        paused = false;
        return { json: connection() };
      },
      ...challenge,
      "DELETE /connections/c-1": () => {
        deleted = true;
        return { status: 204 };
      },
    });
    passkeys();
    open("/connections/c-1");
    expect(await screen.findByText("Paused, checked today")).toBeTruthy();
    expect(screen.getByText(/refused the credential/)).toBeTruthy();
    expect(await screen.findByText(/^Check of the connection: Failed. The system asked to try again later/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /^Collect now/ })).toBeNull();
    click("Continue: Payments code");
    expect(await screen.findByRole("button", { name: "Pause: Payments code" })).toBeTruthy();
    expect(calls.calls.find((c) => c.method === "PUT")?.body).toEqual({ paused: false });
    click("Delete Payments code");
    fireEvent.click(await screen.findByRole("button", { name: "Confirm with your passkey" }));
    expect(await screen.findByText(/This connection was deleted/)).toBeTruthy();
    const subject = { action: "deleteConnection", resourceType: "connection", resourceId: "c-1" };
    expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({ ...subject, resourceDigest: await digest(subject, {}) });
  });

  it("only shows them to an assessor", async () => {
    portal("internal_assessor");
    open(PAGE);
    expect(await screen.findByText("Payments code")).toBeTruthy();
    await screen.findByText(/^Branch protection: Done/);
    expect(screen.queryByRole("button", { name: /Collect|Stop|Pause|Delete|Connect|Choose/ })).toBeNull();
  });
});

describe("versions of evidence", () => {
  const BASE = `/organizations/${ORG}/assessments/a-1/evidence`;

  it("replaces a file with a newer one", async () => {
    const calls = core("compliance_manager", {
      "GET /evidence/records/ev-1": { json: RECORD },
      "POST /evidence/uploads": { status: 201, json: { url: "https://files.example.test/", fields: { key: "k" } } },
      "POST https://files.example.test/": { status: 204 },
      "GET /assessments/a-1/evidence-uploads": items(uploaded()),
    });
    open(`${BASE}/ev-1`);
    fireEvent.click(await screen.findByRole("link", { name: "Replace with a newer file" }));
    expect(await screen.findByText(/becomes version 2 of this evidence/)).toBeTruthy();
    fireEvent.change(screen.getByLabelText("File"), { target: { files: [new File(["a,b"], "new.csv")] } });
    click("Upload");
    await screen.findByRole("heading", { name: "Evidence" });
    expect(calls.posts("/evidence/uploads")[0]?.body).toMatchObject({
      replacesEvidenceId: "ev-1",
      requirementIds: ["SDS-1.1"],
    });
  });

  it("shows the source of collected evidence and its versions", async () => {
    const version = (evidenceVersion: number, current: boolean) => ({
      evidenceVersion,
      current,
      fileName: "github-branch-protection.json",
      sourceSystem: "github",
      collectionMethod: "automatic",
      trustLevel: "T4_direct_system_api",
      contributedByMe: false,
      acceptedAt: "2026-12-29T10:00:00Z",
    });
    core("compliance_manager", {
      "GET /evidence/records/ev-1": {
        json: {
          ...RECORD,
          evidenceVersion: 2,
          sourceSystem: "github",
          sourceResource: "demo-shop/payments",
          collectionMethod: "automatic",
          trustLevel: "T4_direct_system_api",
        },
      },
      "GET /evidence/records/ev-1/versions": items(version(2, true), version(1, false)),
      "GET /assessments/a-1/evidence-uploads": items(
        uploaded({ uploadId: "u-2", collected: true, evidenceVersion: 2 }),
        uploaded({ collected: true, evidenceVersion: 1, replaced: true }),
      ),
    });
    open(`${BASE}/ev-1`);
    expect(await screen.findByText("GitHub, demo-shop/payments")).toBeTruthy();
    expect(await screen.findByText(/Version 1: github-branch-protection.json$/)).toBeTruthy();
    expect(screen.getByText(/What was recorded about it no longer counts/)).toBeTruthy();
    expect(screen.queryByRole("link", { name: "Replace with a newer file" })).toBeNull();
    await accessible();
    cleanup();
    open(BASE);
    expect(await screen.findByText("Version 2")).toBeTruthy();
    expect(screen.getAllByText(/read from a connected system, asked for by you/)).toHaveLength(2);
    expect(screen.getByText(/Replaced by a newer version/)).toBeTruthy();
  });
});
