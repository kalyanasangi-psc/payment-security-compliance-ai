import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { ASSESSMENT, ORG, REQUIREMENT } from "./test/core";
import { accessible, challenge, click, core, fill, open, passkeys, signedWhatWasSent } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const ONE = "/assessments/a-1/requirements/SDS-1.2";
const TEXT = "/evidence/records/v-1/content?page=1";
const READING = {
  definitionId: "SDS-EV-KEYREV",
  answers: { performed: true },
  procedureTypes: ["document_review"],
  evidenceDate: "2026-12-01",
  recordedBy: "assessor@one.example.test",
  recordedByMe: false,
  recordedAt: "2026-12-28T11:00:00Z",
};
const ITEM = {
  evidenceId: "v-1",
  evidenceVersion: 1,
  fileName: "key-review.csv",
  trustLevel: "T2_manual_upload",
  contributedByMe: false,
  acceptedAt: "2026-12-28T10:00:00Z",
  counts: true,
  readings: [] as object[],
};
const QUESTION = { fact: "performed", type: "boolean", text: "Were all encryption keys reviewed?" };
const COUNT = { fact: "keys", type: "integer", text: "How many keys are there?" };
const evidence = (item: object = {}, ...questions: object[]) => ({
  [`GET ${ONE}/evidence`]: {
    json: {
      definitions: [{ definitionId: "SDS-EV-KEYREV", title: "Annual key review record", validityDays: 365, questions }],
      items: [{ ...ITEM, ...item }],
    },
  },
});
const page = (text: string, pages = 1, number = 1) => ({
  json: { evidenceId: "v-1", evidenceVersion: 1, page: number, pages, text },
});
const requirement = (status: object, proposals: object[] = []) => ({
  [`GET ${ONE}`]: {
    json: {
      status: { ...REQUIREMENT, applicability: "applicable", ...status },
      title: "Review keys annually",
      text: null,
      procedures: [],
      proposals,
      changes: [],
    },
  },
});
const proposal = (byMe: boolean) => ({
  proposalId: "pr-1",
  dimension: "finding",
  proposedValue: "satisfied",
  resultingValue: "satisfied",
  verdict: "allowed",
  rationale: "All keys were reviewed",
  source: "human",
  author: "assessor@one.example.test",
  byMe,
  reviewId: null,
  createdAt: "2026-12-28T12:00:00Z",
});

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("reading evidence", () => {
  const address = `${BASE}/requirements/SDS-1.2/evidence/v-1`;

  it("shows the text as text, whatever it contains", async () => {
    core("internal_assessor", {
      ...evidence({}, QUESTION),
      [`GET ${TEXT}`]: page('<img src=x onerror="alert(1)"> [a](https://example.test)'),
    });
    open(address);
    const text = await screen.findByRole("region", { name: "Text of the file" });
    expect(text.textContent).toBe('<img src=x onerror="alert(1)"> [a](https://example.test)');
    expect(text.children).toHaveLength(0);
    await accessible();
  });

  it("goes through the pages", async () => {
    core("security_manager", {
      ...evidence({}, QUESTION),
      [`GET ${TEXT}`]: page("first", 2),
      "GET /evidence/records/v-1/content?page=2": page("second", 2, 2),
    });
    open(address);
    await screen.findByText("first");
    click("Next page");
    await screen.findByText("second");
    expect(screen.getByText("Page 2 of 2")).toBeTruthy();
    // Only assessors record.
    expect(screen.getByText("An assessor records what the evidence shows.")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Save the answers" })).toBeNull();
  });

  it("explains why a text is not shown", async () => {
    core("internal_assessor", {
      ...evidence({}, QUESTION),
      [`GET ${TEXT}`]: { status: 409, json: { code: "EVIDENCE_CHANGED", title: "Conflict", status: 409 } },
    });
    open(address);
    expect((await screen.findByRole("alert")).textContent).toContain("not the one that was checked");
  });

  it("records the answers with their date and the way they were checked", async () => {
    const calls = core("internal_assessor", {
      ...evidence({}, QUESTION, COUNT),
      [`GET ${TEXT}`]: page("key | reviewed"),
      "POST /evidence/records/v-1/readings": { status: 201, json: { readingId: "g-1", reopened: ["SDS-1.2"] } },
    });
    open(address);
    await screen.findByRole("button", { name: "Save the answers" });
    fill("Were all encryption keys reviewed?", "false");
    fill("How many keys are there?", "12");
    fill("Date the evidence is from", "2026-12-01");
    click("Save the answers");
    expect(screen.getByRole("alert").textContent).toBe("Say how you checked it.");
    expect(calls.posts("/evidence/records/v-1/readings")).toEqual([]);
    fireEvent.click(screen.getByLabelText("I read the document"));
    click("Save the answers");
    await screen.findByText("Your answers are saved.");
    expect(screen.getByText(/has to be judged again/)).toBeTruthy();
    expect(calls.posts("/evidence/records/v-1/readings")[0]?.body).toEqual({
      evidenceVersion: 1,
      definitionId: "SDS-EV-KEYREV",
      evidenceDate: "2026-12-01",
      procedureTypes: ["document_review"],
      answers: { performed: false, keys: 12 },
    });
    await accessible();
  });

  it.each([
    ["the person contributed the file", { contributedByMe: true }, [QUESTION], /You contributed this evidence/],
    ["the pack has no questions", {}, [], /has no questions about it/],
  ])("offers no form when %s", async (_, item, questions, text) => {
    core("internal_assessor", { ...evidence(item, ...questions), [`GET ${TEXT}`]: page("x") });
    open(address);
    await screen.findByText(text);
    expect(screen.queryByRole("button", { name: "Save the answers" })).toBeNull();
  });

  it("says so when the file does not belong to the requirement", async () => {
    core("internal_assessor", evidence({ evidenceId: "v-2" }));
    open(address);
    await screen.findByText(/does not belong to the requirement/);
  });
});

describe("judging a requirement", () => {
  const address = `${BASE}/requirements/SDS-1.2`;

  it("shows what was recorded, and sends the evidence a person relies on", async () => {
    const calls = core("internal_assessor", {
      ...evidence({ readings: [READING] }, QUESTION),
      ...requirement({}),
      [`POST ${ONE}/proposals`]: {
        json: {
          verdict: "downgraded",
          resultingValue: "insufficient",
          etag: '"rs-1-2"',
          violations: [{ code: "GUARDRAIL_G2_EVIDENCE_TOO_OLD", message: "old" }],
        },
      },
    });
    open(address);
    await screen.findByText("Were all encryption keys reviewed? Yes");
    expect(screen.getByRole("link", { name: "key-review.csv" }).getAttribute("href")).toBe(`${address}/evidence/v-1`);
    await accessible();
    const form = within(screen.getByRole("form", { name: "Is the evidence sufficient?" }));
    fireEvent.change(form.getByLabelText("Evidence check"), { target: { value: "sufficient" } });
    fireEvent.click(form.getByLabelText("key-review.csv"));
    fireEvent.change(form.getByLabelText("Reason"), { target: { value: "All keys are listed" } });
    fireEvent.click(form.getByRole("button", { name: "Save" }));
    await screen.findByText("Saved: Insufficient.");
    expect(screen.getByText("The evidence is older than the compliance pack allows.")).toBeTruthy();
    const sent = calls.posts(`${ONE}/proposals`)[0];
    expect(sent?.headers.get("If-Match")).toBe(REQUIREMENT.etag);
    expect(sent?.body).toEqual({
      dimension: "evidenceValidation",
      proposedValue: "sufficient",
      rationale: "All keys are listed",
      evidenceIds: ["v-1"],
    });
  });

  it("offers no judgement before it is clear that the requirement applies", async () => {
    core("internal_assessor", { ...evidence(), ...requirement({ applicability: "undetermined" }) });
    open(address);
    await screen.findByRole("heading", { name: "Evidence" });
    expect(screen.queryByRole("form", { name: /sufficient|satisfied/ })).toBeNull();
  });

  it("asks nothing about evidence for people who may not open it", async () => {
    const calls = core("readonly_auditor", requirement({}));
    open(address);
    await screen.findByRole("heading", { name: "Where it stands" });
    expect(calls.calls.filter((c) => c.path.endsWith("/evidence"))).toEqual([]);
    expect(screen.queryByRole("heading", { name: "Evidence" })).toBeNull();
  });

  it("a second person accepts the result with a passkey for exactly this state", async () => {
    passkeys();
    const calls = core("compliance_manager", {
      ...evidence(),
      ...requirement({ finding: "satisfied" }, [proposal(false)]),
      ...challenge,
      [`POST ${ONE}/acceptance`]: { json: { verdict: "allowed", resultingValue: "satisfied", etag: '"rs-1-3"' } },
    });
    open(address);
    await screen.findByLabelText("Decision");
    fill("Decision", "accept");
    await accessible();
    click("Confirm with your passkey");
    await screen.findByText("Your decision is saved.");
    const subject = {
      action: "acceptRequirementConclusion",
      resourceType: "requirement_status",
      resourceId: "a-1:SDS-1.2",
    };
    const sent = await signedWhatWasSent(calls, `${ONE}/acceptance`, subject);
    expect(sent?.body).toEqual({ decision: "accept" });
  });

  it("not by the person who proposed it", async () => {
    core("internal_assessor", { ...evidence(), ...requirement({ finding: "satisfied" }, [proposal(true)]) });
    open(address);
    await screen.findByText(/You proposed this yourself/);
    expect(screen.queryByRole("form", { name: "Your acceptance" })).toBeNull();
  });

  it("changes nothing in a closed version", async () => {
    core("compliance_manager", {
      ...evidence(),
      ...requirement({ finding: "satisfied" }),
      "GET /assessments/a-1": { json: { ...ASSESSMENT, immutable: true } },
    });
    open(address);
    await screen.findByRole("link", { name: "key-review.csv" });
    expect(screen.queryByRole("form")).toBeNull();
  });
});

describe("an accepted result", () => {
  // As Core reports it; the approval of a requirement is something else and stays "not_required".
  it("is not offered for acceptance again", async () => {
    const humanAcceptance = { acceptedBy: "11111111-1111-4111-8111-111111111111", acceptedAt: "2026-12-28T12:00:00Z" };
    core("internal_assessor", { ...evidence(), ...requirement({ finding: "satisfied", humanAcceptance }) });
    open(`${BASE}/requirements/SDS-1.2`);
    expect(await screen.findByText("A second person has accepted this result.")).toBeTruthy();
    expect(screen.queryByRole("form", { name: "Your acceptance" })).toBeNull();
  });
});

describe("a closed assessment", () => {
  it("goes on in a new version, also of the compliance pack", async () => {
    const calls = core("compliance_manager", {
      "GET /assessments/a-1": { json: { ...ASSESSMENT, lifecycleState: "approved_readiness", immutable: true } },
      "GET /packs": {
        json: [
          {
            packId: "sds-1",
            name: "Sample standard",
            versions: [
              { version: "0.1.0", state: "superseded", advisories: [] },
              { version: "0.2.0", state: "published", advisories: [] },
            ],
          },
        ],
      },
      "POST /assessments/a-1/versions": { status: 202, json: { reviewId: "r-9" } },
    });
    open(BASE);
    fireEvent.click(await screen.findByRole("button", { name: "Ask for a new version…" }));
    await waitFor(() => {
      expect(screen.getByLabelText("Compliance pack")).toBeTruthy();
    });
    fill("Compliance pack", "0.2.0");
    fill("Why a new version is needed", "Yearly review");
    await accessible();
    click("Ask for it");
    await screen.findByText(/Somebody else has to approve it/);
    expect(calls.posts("/assessments/a-1/versions")[0]?.body).toEqual({
      reason: "Yearly review",
      migrateTo: [{ packId: "sds-1", packVersion: "0.2.0" }],
    });
  });
});
