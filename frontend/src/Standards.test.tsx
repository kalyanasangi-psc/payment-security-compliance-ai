import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import axe from "axe-core";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { forgetSession } from "./api/client";
import { fakeCore, LISTS, member, ORG, RECORD } from "./test/core";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const LINKS = "/assessments/a-1/links";
const SHARED = "GET /assessments/a-1/shared-evidence";
const one = (changes: object = {}) => ({
  assessmentId: "a-1",
  name: "Yearly check",
  packId: "sds-1",
  packVersion: "0.1.0",
  lifecycleState: "gap_analysis",
  closed: false,
  linked: false,
  total: 7,
  satisfied: 3,
  notSatisfied: 1,
  open: 2,
  notApplicable: 1,
  ...changes,
});
const other = (changes: object = {}) =>
  one({ assessmentId: "a-2", name: "Second check", packId: "sds-2", packVersion: "1.1.0", satisfied: 0, ...changes });
const links = (item: object, sampleControls: boolean | null = true) => ({
  json: { current: one(), items: [item], sampleControls, label: "internal_readiness_not_official_score" },
});
const offer = (changes: object = {}) => ({
  sharedEvidenceId: "s-1",
  incoming: true,
  evidenceId: "ev-1",
  evidenceVersion: 1,
  fileName: "review.csv",
  trustLevel: "T2_manual_upload",
  acceptedAt: "2026-12-28T10:00:00Z",
  sourcePackId: "sds-2",
  targetPackId: "sds-1",
  definitionId: "SDS-EV-KEYREV",
  title: "Key review",
  requirementIds: ["SDS-1.2"],
  controls: ["Regular security routine"],
  status: "offered",
  current: true,
  mayDecide: true,
  scopeFits: null,
  ageFits: null,
  methodFits: null,
  coverageFits: null,
  comment: null,
  decidedAt: null,
  withdrawalReason: null,
  createdAt: "2026-12-29T10:00:00Z",
  etag: '"se-0"',
  ...changes,
});
const items = (...all: object[]) => ({ json: { items: all } });

function core(role: string, routes: Parameters<typeof fakeCore>[0] = {}) {
  return fakeCore({
    ...LISTS,
    ...member(role),
    [`GET ${LINKS}`]: links(other({ linked: true })),
    [SHARED]: items(),
    ...routes,
  });
}
function open(path: string) {
  window.history.pushState(null, "", path.startsWith("/organizations") ? path : BASE + path);
  render(<App />);
}
async function accessible() {
  const result = await axe.run(document.body, { rules: { "color-contrast": { enabled: false } } });
  expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join()}`)).toEqual([]);
}
const button = (name: string | RegExp) => screen.getByRole("button", { name });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("the standards side by side", () => {
  it("shows each result on its own and no combined one", async () => {
    core("readonly_auditor");
    open("");
    fireEvent.click(await screen.findByRole("link", { name: "Standards" }));
    const row = (await screen.findByRole("rowheader", { name: "sds-2 1.1.0" })).closest("tr");
    expect(row?.textContent).toContain("Second check");
    expect(screen.getByRole("link", { name: "Second check" }).getAttribute("href")).toBe(
      `/organizations/${ORG}/assessments/a-2`,
    );
    expect(screen.getAllByRole("row")).toHaveLength(3);
    expect(screen.getByText(/no combined score/)).toBeTruthy();
    expect(screen.getByText(/not an official score/)).toBeTruthy();
    expect(screen.getByText(/invented sample/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /link/i })).toBeNull();
    expect(screen.queryByRole("heading", { name: "Shared evidence" })).toBeNull();
    await accessible();
  });

  it("links and ends a link", async () => {
    const calls = core("compliance_manager", {
      [`GET ${LINKS}`]: links(other()),
      [`POST ${LINKS}`]: () => {
        calls.routes[`GET ${LINKS}`] = links(other({ linked: true }));
        return { status: 201, json: {} };
      },
      [`DELETE ${LINKS}/a-2`]: () => {
        calls.routes[`GET ${LINKS}`] = links(other(), null);
        return { status: 204 };
      },
    });
    open("/standards");
    fireEvent.click(await screen.findByRole("button", { name: "Link Second check" }));
    fireEvent.click(await screen.findByRole("button", { name: "End the link with Second check" }));
    expect(await screen.findByRole("button", { name: "Link Second check" })).toBeTruthy();
    expect(calls.posts(LINKS)[0]?.body).toEqual({ assessmentId: "a-2" });
    expect(screen.getByText(/no approved control library/)).toBeTruthy();
    await accessible();
  });

  it("is reached from the product", async () => {
    core("compliance_manager");
    open(`/organizations/${ORG}/products`);
    const link = await screen.findByRole("link", { name: "sds-1: Yearly check" });
    expect(link.getAttribute("href")).toBe(`${BASE}/standards`);
    await accessible();
  });
});

describe("shared evidence", () => {
  const DECISION = "/shared-evidence/s-1/decision";

  it("is accepted only when everything fits, and refused with a reason otherwise", async () => {
    const calls = core("internal_assessor", {
      [SHARED]: items(offer()),
      [`POST ${DECISION}`]: () => {
        calls.routes[SHARED] = items(offer({ status: "accepted", etag: '"se-1"' }));
        return { json: {} };
      },
    });
    open("/standards");
    expect(await screen.findByText(/does not count yet/)).toBeTruthy();
    fireEvent.click(button("Check review.csv for this standard"));
    expect(button("Refuse")).toBeTruthy();
    expect(screen.getByLabelText("What does not fit").hasAttribute("required")).toBe(true);
    const form = screen.getByRole("form", { name: "Check review.csv" });
    within(form)
      .getAllByRole("checkbox")
      .forEach((c) => fireEvent.click(c));
    await accessible();
    fireEvent.click(button("Accept for this standard"));
    expect(await screen.findByText(/own questions still have to be answered/)).toBeTruthy();
    expect(screen.getByRole("link", { name: "SDS-1.2" }).getAttribute("href")).toBe(
      `${BASE}/requirements/SDS-1.2/evidence/ev-1`,
    );
    const [sent] = calls.posts(DECISION);
    expect(sent?.body).toEqual({
      accept: true,
      scopeFits: true,
      ageFits: true,
      methodFits: true,
      coverageFits: true,
    });
    expect(sent?.headers.get("If-Match")).toBe('"se-0"');
  });

  it("is not checked by whoever offered it, nor by a manager", async () => {
    core("internal_assessor", { [SHARED]: items(offer({ mayDecide: false }), offer({ sharedEvidenceId: "s-2", incoming: false })) });
    open("/standards");
    expect(await screen.findByText(/somebody else has to check it/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /^Check/ })).toBeNull();
    cleanup();
    core("compliance_manager", { [SHARED]: items(offer()) });
    open("/standards");
    expect(await screen.findByRole("button", { name: "Withdraw review.csv" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: /^Check/ })).toBeNull();
  });

  it("is withdrawn with a reason", async () => {
    const calls = core("compliance_manager", {
      [SHARED]: items(offer({ status: "accepted", etag: '"se-1"' })),
      "POST /shared-evidence/s-1/withdrawal": { json: {} },
    });
    open("/standards");
    fireEvent.click(await screen.findByRole("button", { name: "Withdraw review.csv" }));
    fireEvent.change(screen.getByLabelText("Why it is withdrawn"), { target: { value: "Wrong system" } });
    fireEvent.click(button("Withdraw"));
    await waitFor(() => {
      expect(calls.posts("/shared-evidence/s-1/withdrawal")[0]?.body).toEqual({ reason: "Wrong system" });
    });
  });

  const COMMON = {
    assessmentId: "a-2",
    assessmentName: "Second check",
    packId: "sds-2",
    definitionId: "SDS2-EV-LOG",
    title: "Log settings",
    requirementIds: ["SDS2-LG-1"],
    controls: ["Regular security routine"],
  };
  const definition = {
    definitionId: "SDS-EV-ENC",
    title: "Encryption settings",
    requirementIds: ["SDS-1.1"],
    evidenceType: "configuration",
    frequency: "quarterly",
    validityDays: 90,
    acceptedEvidence: 0,
    requested: false,
    alsoFor: [COMMON],
  };
  const DEFINED = { "GET /assessments/a-1/evidence-definitions": items(definition) };

  it("is offered from the evidence record", async () => {
    const calls = core("compliance_manager", {
      ...DEFINED,
      "GET /evidence/records/ev-1": { json: RECORD },
      "POST /evidence/records/ev-1/offers": { status: 201, json: {} },
    });
    open("/evidence/ev-1");
    const form = await screen.findByRole("form", { name: "Offer to a linked assessment" });
    fireEvent.change(within(form).getByLabelText("For"), { target: { value: "a-2 SDS2-EV-LOG" } });
    fireEvent.click(within(form).getByRole("button", { name: "Offer" }));
    expect(await screen.findByText(/^Offered\./)).toBeTruthy();
    expect(calls.posts("/evidence/records/ev-1/offers")[0]?.body).toEqual({
      evidenceVersion: 1,
      assessmentId: "a-2",
      definitionId: "SDS2-EV-LOG",
    });
  });

  it("is requested once for both", async () => {
    const calls = core("compliance_manager", {
      ...DEFINED,
      "GET /assessments/a-1/evidence-request-owners": items({ userId: "p-1", email: "contributor@one.example.test" }),
      "POST /assessments/a-1/evidence-requests": { status: 201, json: {} },
    });
    open("/requests/new");
    fireEvent.change(await screen.findByLabelText("Evidence"), { target: { value: "SDS-EV-ENC" } });
    fireEvent.click(screen.getByRole("checkbox", { name: /Second check \(sds-2\)/ }));
    await accessible();
    fireEvent.change(screen.getByLabelText("Owner"), { target: { value: "p-1" } });
    const due = new Date(Date.now() + 864e5).toISOString().slice(0, 10);
    fireEvent.change(screen.getByLabelText("Due date"), { target: { value: due } });
    fireEvent.click(button("Ask"));
    await waitFor(() => {
      expect(calls.posts("/assessments/a-1/evidence-requests")[0]?.body).toMatchObject({
        alsoFor: [{ assessmentId: "a-2", definitionId: "SDS2-EV-LOG" }],
      });
    });
  });

  it("is suggested when the same file is uploaded again", async () => {
    let tries = 0;
    const calls = core("compliance_manager", {
      "POST /evidence/uploads": () => {
        tries += 1;
        return tries === 1
          ? { status: 409, json: { code: "EVIDENCE_KNOWN", title: "Known", evidenceId: "ev-9", evidenceVersion: 1, assessmentId: "a-2" } }
          : { status: 500, json: { code: "INTERNAL", title: "Internal error" } };
      },
    });
    open("/evidence/new?requirement=SDS-1.2");
    fireEvent.change(await screen.findByLabelText("File"), { target: { files: [new File(["a"], "a.txt")] } });
    fireEvent.click(button("Upload"));
    const link = await screen.findByRole("link", { name: "Open that evidence" });
    expect(link.getAttribute("href")).toBe(`/organizations/${ORG}/assessments/a-2/evidence/ev-9`);
    await accessible();
    fireEvent.click(button("Upload it again anyway"));
    await waitFor(() => {
      expect(calls.posts("/evidence/uploads")[1]?.body).toMatchObject({ despiteKnownFile: true });
    });
    const [first, second] = calls.posts("/evidence/uploads");
    expect(second?.headers.get("Idempotency-Key")).not.toBe(first?.headers.get("Idempotency-Key"));
    // It failed for another reason: trying again is still the same upload.
    await screen.findByRole("alert");
    fireEvent.click(button("Upload"));
    await waitFor(() => {
      expect(calls.posts("/evidence/uploads")).toHaveLength(3);
    });
    const third = calls.posts("/evidence/uploads")[2];
    expect(third?.body).toMatchObject({ despiteKnownFile: true });
    expect(third?.headers.get("Idempotency-Key")).toBe(second?.headers.get("Idempotency-Key"));
  });
});

describe("what needs another look", () => {
  it("names each cause and requirement as a hint", async () => {
    const hint = (cause: string, detail: string | null) => ({
      cause,
      subjectId: cause,
      requirementIds: ["SDS-1.2"],
      detail,
      since: "2026-12-29",
    });
    core("internal_assessor", {
      "GET /assessments/a-1/look-again": items(
        hint("evidence_expired", "Key review"),
        hint("value_changed", "Build checks"),
        hint("standard_changed", "0.8.0"),
        hint("shared_evidence_changed", null),
      ),
    });
    open("");
    const region = await screen.findByRole("region", { name: "Needs another look" });
    expect(within(region).getByText(/older than this standard allows/)).toBeTruthy();
    expect(within(region).getByText(/now says something else/)).toBeTruthy();
    expect(within(region).getByText(/version 0\.8\.0 of the standard/)).toBeTruthy();
    expect(within(region).getByText(/^Shared evidence: replaced or withdrawn/)).toBeTruthy();
    expect(within(region).getByText(/No result was changed/)).toBeTruthy();
    expect(within(region).getAllByRole("link", { name: "SDS-1.2" })).toHaveLength(4);
    await accessible();
  });

  it("is not shown when there is nothing", async () => {
    core("internal_assessor");
    open("");
    await screen.findByRole("heading", { name: "Coverage" });
    expect(screen.queryByRole("heading", { name: "Needs another look" })).toBeNull();
  });
});
