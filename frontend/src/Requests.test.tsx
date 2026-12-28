import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import axe from "axe-core";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { forgetSession } from "./api/client";
import { fakeCore, LISTS, member, ORG, uploaded } from "./test/core";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const REQUESTS = "/assessments/a-1/evidence-requests";
const DAY = 86_400_000;
const inDays = (days: number) => new Date(Date.now() + days * DAY).toISOString().slice(0, 10);

function request(changes: object = {}) {
  return {
    evidenceRequestId: "r-1",
    definitionId: "SDS-EV-ENC",
    title: "Encryption settings",
    requirementIds: ["SDS-1.1", "SDS-1.2"],
    ownerUserId: "p-1",
    ownedByMe: false,
    dueDate: inDays(10),
    status: "requested",
    blockedReason: null,
    acceptedUploads: 0,
    versionClosed: false,
    createdAt: new Date().toISOString(),
    etag: '"er-1"',
    ...changes,
  };
}

const MEMBERS = {
  "GET /memberships?limit=200": {
    json: {
      items: [
        { membershipId: "m-1", userId: "p-1", email: "contributor@one.example.test", kind: "member", roles: ["evidence_contributor"] },
        { membershipId: "m-2", userId: "p-2", email: "owner@one.example.test", kind: "member", roles: ["product_owner"] },
        { membershipId: "m-3", userId: "p-3", email: "auditor@one.example.test", kind: "member", roles: ["readonly_auditor"] },
        { membershipId: "m-4", userId: "p-4", email: "left@one.example.test", kind: "member", roles: ["product_owner"], validTo: "2026-01-01T00:00:00Z" },
      ],
      nextCursor: null,
    },
  },
};
const definition = (changes: object = {}) => ({
  definitionId: "SDS-EV-ENC",
  title: "Encryption settings",
  requirementIds: ["SDS-1.1"],
  evidenceType: "configuration",
  frequency: "quarterly",
  validityDays: 90,
  acceptedEvidence: 0,
  requested: false,
  ...changes,
});
const list = (...items: object[]) => ({ json: { items, nextCursor: null } });
const BROKEN = { status: 500, json: { title: "Internal error", code: "INTERNAL", correlationId: "ref-5" } };

function core(role: string, routes: Parameters<typeof fakeCore>[0]) {
  return fakeCore({ ...LISTS, ...MEMBERS, ...member(role), ...routes });
}

function open(path: string) {
  window.history.pushState(null, "", BASE + path);
  render(<App />);
}

async function accessible() {
  const result = await axe.run(document.body, { rules: { "color-contrast": { enabled: false } } });
  expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join()}`)).toEqual([]);
}

function fill(name: string, value: string) {
  fireEvent.change(screen.getByLabelText(name), { target: { value } });
}

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("the list of requests", () => {
  it("shows owner, due date, what is overdue and why something is blocked", async () => {
    core("compliance_manager", {
      [`GET ${REQUESTS}`]: list(
        request({ dueDate: inDays(-3) }),
        request({ evidenceRequestId: "r-2", title: "Key review", status: "blocked", blockedReason: "Being replaced", ownerUserId: "gone" }),
        request({ evidenceRequestId: "r-3", title: "Old one", status: "collected", acceptedUploads: 1, dueDate: inDays(-9) }),
      ),
    });
    open("");
    fireEvent.click(await screen.findByRole("link", { name: "Evidence requests" }));
    const first = (await screen.findByRole("rowheader", { name: "Encryption settings" })).closest("tr");
    expect(first?.textContent).toContain("contributor@one.example.test");
    expect(screen.getAllByText("Overdue")).toHaveLength(1);
    expect(screen.getByText("Being replaced")).toBeTruthy();
    expect(screen.getByText("No longer a member")).toBeTruthy();
    expect(screen.getByText("1 file passed the checks")).toBeTruthy();
    expect(screen.queryByRole("link", { name: "Upload for Old one" })).toBeNull();
    expect(screen.getByText(/decided in a review/)).toBeTruthy();
    await accessible();
  });

  it("shows contributors theirs, without names or changes", async () => {
    const calls = core("evidence_contributor", { [`GET ${REQUESTS}`]: list(request({ ownedByMe: true })) });
    open("/requests");
    expect(await screen.findByRole("cell", { name: "You" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: /Change/ })).toBeNull();
    expect(screen.queryByRole("link", { name: "Ask for evidence" })).toBeNull();
    expect(calls.calls.some((c) => c.path.startsWith("/memberships"))).toBe(false);
    await accessible();
  });

  it("stays usable for a manager who may not see the names", async () => {
    core("compliance_manager", {
      [`GET ${REQUESTS}`]: list(request(), request({ evidenceRequestId: "r-2", title: "Of last year", versionClosed: true, dueDate: inDays(-40) })),
      "GET /memberships?limit=200": { status: 403, json: { code: "SCOPE_TOO_NARROW" } },
      "GET /assessments/a-1/evidence-definitions": list(definition()),
    });
    open("/requests");
    expect(await screen.findAllByRole("cell", { name: "A colleague" })).toHaveLength(2);
    expect(screen.queryByRole("button", { name: /Change/ })).toBeNull();
    expect(screen.queryByRole("link", { name: "Upload for Of last year" })).toBeNull();
    expect(screen.queryByText("Overdue")).toBeNull();
    fireEvent.click(screen.getByRole("link", { name: "Ask for evidence" }));
    expect((await screen.findByRole("alert")).textContent).toContain("whole company");
    await accessible();
  });

  it("finds the owner on a later page of members", async () => {
    core("org_admin", {
      [`GET ${REQUESTS}`]: list(request({ ownerUserId: "p-9" })),
      "GET /memberships?limit=200": { json: { items: [], nextCursor: "n 2" } },
      "GET /memberships?limit=200&cursor=n%202": list({ membershipId: "m-9", userId: "p-9", email: "late@one.example.test", kind: "member", roles: ["org_admin"] }),
    });
    open("/requests");
    expect(await screen.findByRole("cell", { name: "late@one.example.test" })).toBeTruthy();
  });

  it("says when there is nothing, and offers to try again after a failure", async () => {
    const calls = core("readonly_auditor", { [`GET ${REQUESTS}`]: BROKEN });
    open("/requests");
    expect((await screen.findByRole("alert")).textContent).toContain("ref-5");
    calls.routes[`GET ${REQUESTS}`] = list();
    fireEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("No evidence has been requested.")).toBeTruthy();
    await accessible();
  });
});

describe("changing a request", () => {
  it("sends only what changed, with the version that was read", async () => {
    const calls = core("org_admin", {
      [`GET ${REQUESTS}`]: list(request({ status: "partially_collected", acceptedUploads: 1 })),
      "PATCH /evidence-requests/r-1": { status: 412, json: { detail: "The request changed since it was read", code: "PRECONDITION_FAILED" } },
    });
    open("/requests");
    fireEvent.click(await screen.findByRole("button", { name: "Change Encryption settings" }));
    expect(document.activeElement?.textContent).toBe("Change: Encryption settings");
    const owners = within(screen.getByLabelText("Owner")).getAllByRole("option");
    expect(owners.map((o) => o.textContent).join()).not.toMatch(/auditor@|left@/);
    fill("State", "blocked");
    fill("Why the evidence cannot be collected", "Being replaced");
    await accessible();
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    expect((await screen.findByRole("alert")).textContent).toContain("changed since it was read");
    calls.routes["PATCH /evidence-requests/r-1"] = { json: request() };
    calls.routes[`GET ${REQUESTS}`] = list(request({ status: "blocked", blockedReason: "Being replaced" }));
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("Being replaced")).toBeTruthy();
    const sent = calls.calls.filter((c) => c.method === "PATCH");
    expect(sent.map((c) => c.body)).toEqual(Array(2).fill({ status: "blocked", blockedReason: "Being replaced" }));
    expect(sent[0]?.headers.get("If-Match")).toBe('"er-1"');
    expect(sent[0]?.headers.get("X-CSRF-Token")).toBe("csrf-1");
  });
});

describe("asking for evidence", () => {
  const REQUIREMENTS = {
    "GET /assessments/a-1/requirements?limit=200": list({ requirementId: "SDS-1.1", applicability: "undetermined" }),
  };

  it("sends the request and returns to the list", async () => {
    const calls = core("compliance_manager", {
      ...REQUIREMENTS,
      "GET /assessments/a-1/evidence-definitions": list(definition(), definition({ definitionId: "B", title: "Asked before", requested: true })),
      [`POST ${REQUESTS}`]: { status: 422, json: { detail: "This person may not upload evidence for this product", code: "OWNER_NOT_ELIGIBLE" } },
      [`GET ${REQUESTS}`]: list(request()),
    });
    open("/requests/new");
    await screen.findByLabelText("Evidence");
    expect(screen.queryByRole("option", { name: "Asked before" })).toBeNull();
    fill("Evidence", "SDS-EV-ENC");
    expect(await screen.findByText("SDS-1.1 (applicability: undetermined)")).toBeTruthy();
    fill("Owner", "p-1");
    fill("Due date", "2027-02-01");
    await accessible();
    fireEvent.click(screen.getByRole("button", { name: "Ask" }));
    expect((await screen.findByRole("alert")).textContent).toContain("may not upload");
    calls.routes[`POST ${REQUESTS}`] = { status: 201, json: { evidenceRequestId: "r-1" } };
    fireEvent.click(screen.getByRole("button", { name: "Ask" }));
    await screen.findByRole("rowheader", { name: "Encryption settings" });
    expect(calls.posts(REQUESTS)[1]?.body).toEqual({
      definitionId: "SDS-EV-ENC",
      ownerUserId: "p-1",
      dueDate: "2027-02-01",
      despiteExistingEvidence: false,
    });
  });

  it("asks for a confirmation when evidence exists", async () => {
    core("compliance_manager", { ...REQUIREMENTS, "GET /assessments/a-1/evidence-definitions": list(definition({ acceptedEvidence: 2 })) });
    open("/requests/new");
    await screen.findByLabelText("Evidence");
    fill("Evidence", "SDS-EV-ENC");
    expect(screen.getByText("2 that passed the checks")).toBeTruthy();
    expect(screen.getByLabelText<HTMLInputElement>(/Ask anyway/).required).toBe(true);
  });

  it("says when everything was requested", async () => {
    core("compliance_manager", { ...REQUIREMENTS, "GET /assessments/a-1/evidence-definitions": list(definition({ requested: true })) });
    open("/requests/new");
    expect(await screen.findByText(/has been requested already/)).toBeTruthy();
    cleanup();
    core("compliance_manager", { ...REQUIREMENTS, "GET /assessments/a-1/evidence-definitions": list() });
    open("/requests/new");
    expect(await screen.findByText(/asks for no evidence/)).toBeTruthy();
  });
});

describe("uploading for a request", () => {
  it("offers its requirements and names the request", async () => {
    const target = "http://localhost:5173/local-upload";
    const calls = core("evidence_contributor", {
      [`GET ${REQUESTS}`]: list(request({ ownedByMe: true })),
      [`GET ${REQUESTS}?limit=200`]: list(request({ ownedByMe: true })),
      "POST /evidence/uploads": { status: 201, json: { uploadId: "u-1", url: target, fields: { key: "k" }, expiresAt: "2026-12-28T10:00:00Z" } },
      [`POST ${target}`]: { status: 204 },
      "GET /assessments/a-1/evidence-uploads": list(uploaded()),
    });
    open("/requests");
    fireEvent.click(await screen.findByRole("link", { name: "Upload for Encryption settings" }));
    fireEvent.click(await screen.findByLabelText("SDS-1.2"));
    await accessible();
    fireEvent.change(screen.getByLabelText("File"), { target: { files: [new File(["a,b"], "a.csv")] } });
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    await waitFor(() => {
      expect(calls.posts("/evidence/uploads")[0]?.body).toMatchObject({ evidenceRequestId: "r-1", requirementIds: ["SDS-1.1"] });
    });
    await screen.findByRole("link", { name: "review.csv" });
  });

  it("takes no file for a request that is closed or not theirs", async () => {
    core("evidence_contributor", { [`GET ${REQUESTS}?limit=200`]: list(request({ status: "collected" })) });
    open("/evidence/new?request=r-1");
    expect((await screen.findByRole("alert")).textContent).toContain("closed, or you have no access");
    expect(screen.queryByLabelText("File")).toBeNull();
    expect(screen.getByRole("link", { name: "Go to the requests" }).getAttribute("href")).toBe(`${BASE}/requests`);
  });
});
