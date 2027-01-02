import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { LEAD, ORG, REQUIREMENT } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const ONE = "/assessments/a-1/requirements/SDS-1.2";
const RUNS = "/assessments/a-1/agent-runs";
const on = (mode = "simulated") => ({ "GET /ai-status": { json: { mode } } });
const HOSTILE = '<img src=x onerror="alert(1)"> [click](https://example.test)';

const run = (changes: object = {}, use: object = {}) => ({
  run: {
    runId: "r-1",
    assessmentId: "a-1",
    assessmentVersionId: "av-1",
    graph: "validation_gaps",
    graphVersion: "0.2.0",
    requirementId: null,
    status: "completed",
    initiatedBy: "p-1",
    toolCalls: 9,
    segmentNo: 1,
    segmentEndsAt: "2026-12-29T10:30:00Z",
    createdAt: "2026-12-29T10:00:00Z",
    endedAt: "2026-12-29T10:01:00Z",
    unreviewedRequirements: [],
    endReason: null,
    segmentsLost: 0,
    ...changes,
  },
  startedByMe: true,
  modelCalls: 2,
  tokensIn: 900,
  tokensOut: 100,
  costMicros: 5600,
  openSuggestions: 0,
  ...use,
});
const runs = (...items: object[]) => ({ [`GET ${RUNS}`]: { json: { items } } });

const result = (kind: string, content: object, changes: object = {}) => ({
  suggestionId: `s-${kind}`,
  kind,
  requirementId: "SDS-1.2",
  evidenceId: null,
  evidenceVersion: null,
  definitionId: null,
  content,
  runId: "r-1",
  current: true,
  startedByMe: false,
  createdAt: "2026-12-29T10:00:30Z",
  ...changes,
});
const said = (...items: object[]) => ({ [`GET ${ONE}/ai-results`]: { json: { items } } });
const JUDGEMENT = result("judgement", {
  proposedStatus: "satisfied",
  resultingValue: "insufficient_evidence",
  verdict: "downgraded",
  rationale: HOSTILE,
  quotes: [{ evidenceId: "v-1", quote: "All keys were reviewed.", page: 2 }],
  procedures: [{ procedureId: "SDS-1.1.a", result: "not_shown", evidenceIds: [], reason: "No date is given." }],
});
const SECOND = result("second_opinion", { outcome: "disagree", finding: "satisfied", reasons: "One key is missing.", quotes: [] });
const ANSWERS = result(
  "answers",
  {
    answers: [{ fact: "performed", value: false, quote: "The review was not done.", page: 2 }],
    evidenceDate: { date: "2026-12-01", quote: "1 December 2026", page: 1 },
  },
  { evidenceId: "v-1", evidenceVersion: 1, definitionId: "SDS-EV-KEYREV" },
);
const MEASURE = result("measure", { recommendation: "Review all keys", securityImpact: "Old keys stay", priority: "high" });

const EVIDENCE = {
  [`GET ${ONE}/evidence`]: {
    json: {
      definitions: [
        {
          definitionId: "SDS-EV-KEYREV",
          title: "Annual key review record",
          validityDays: 365,
          acceptableSources: ["manual_export"],
          questions: [{ fact: "performed", type: "boolean", text: "Were all encryption keys reviewed?" }],
        },
      ],
      items: [
        {
          evidenceId: "v-1",
          evidenceVersion: 1,
          fileName: "key-review.csv",
          source: "manual_export",
          trustLevel: "T2_manual_upload",
          contributedByMe: false,
          definitionIds: ["SDS-EV-KEYREV"],
          acceptedAt: "2026-12-28T10:00:00Z",
          counts: true,
          readings: [],
        },
      ],
    },
  },
  [`GET ${ONE}/collected-answers`]: { json: { items: [] } },
  "GET /evidence/records/v-1/scan-results": { json: { evidenceVersion: 1, reports: [] } },
  "GET /evidence/records/v-1/content?page=1": { json: { evidenceId: "v-1", evidenceVersion: 1, page: 1, pages: 2, text: "first" } },
  "GET /evidence/records/v-1/content?page=2": { json: { evidenceId: "v-1", evidenceVersion: 1, page: 2, pages: 2, text: "second" } },
};
const DETAIL = {
  [`GET ${ONE}`]: {
    json: {
      status: { ...REQUIREMENT, applicability: "applicable" },
      title: "Review keys annually",
      text: null,
      procedures: [],
      proposals: [],
      rules: [],
      changes: [],
    },
  },
};

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("the notice", () => {
  it.each([
    ["real", "AI is on. Use invented data only."],
    ["simulated", undefined],
    ["off", undefined],
  ])("on every page, only with a real AI (%s)", async (mode, text) => {
    core("compliance_manager", on(mode));
    open("/organizations");
    await screen.findByRole("heading", { level: 1, name: "Organisations" });
    await waitFor(() => {
      expect(screen.queryByText(/invented data only/)?.textContent).toBe(text);
    });
    await accessible();
  });

  it("asks for the same care when it is not known", async () => {
    core("compliance_manager", { "GET /ai-status": { status: 503, json: { code: "X", title: "x", status: 503 } } });
    open("/organizations");
    await screen.findByText("It is not known whether AI is on. Use invented data only.");
  });
});

describe("AI help", () => {
  it("is offered only where an AI runs", async () => {
    core("compliance_manager");
    open(BASE);
    await screen.findByRole("heading", { level: 1, name: "Yearly check" });
    expect(screen.queryByRole("link", { name: "AI help" })).toBeNull();
  });

  it("starts, follows and stops a run and shows its cost", async () => {
    const calls = core("compliance_manager", {
      ...on(),
      ...runs(),
      [`POST ${RUNS}`]: { status: 201, json: run({ status: "running", endedAt: null }).run },
      [`POST ${RUNS}/r-1/cancel`]: { json: run({ status: "cancelled" }).run },
    });
    open(BASE);
    fireEvent.click(await screen.findByRole("link", { name: "AI help" }));
    await screen.findByText("The AI has not been used for this assessment yet.");
    expect(screen.getByText(/Its answers mean nothing/)).toBeTruthy();
    Object.assign(calls.routes, runs(run({ status: "running", endedAt: null, unreviewedRequirements: null })));
    click("Let the AI read the evidence");
    await screen.findByText(/This page refreshes itself/);
    expect(calls.posts(RUNS)[0]?.body).toEqual({ graph: "validation_gaps" });
    // Not a second time while it works.
    expect(screen.queryByRole("button", { name: "Let the AI read the evidence" })).toBeNull();
    expect(screen.getAllByText(/\$0\.0056/).length).toBeGreaterThan(0);
    await accessible();
    Object.assign(calls.routes, runs(run({ status: "cancelled" })));
    click(/^Stop:/);
    await screen.findByText(/: Stopped/);
    expect(calls.posts(`${RUNS}/r-1/cancel`)).toHaveLength(1);
  });

  it("names what the AI left to people, and lets only its starter continue", async () => {
    const waiting = { status: "interrupted", endedAt: null, unreviewedRequirements: ["SDS-1.2"], endReason: "reported" };
    core("compliance_manager", { ...on(), ...runs(run(waiting, { openSuggestions: 3 }), run({ ...waiting, runId: "r-2" }, { startedByMe: false })) });
    open(`${BASE}/ai`);
    await screen.findByText(/3 suggestions wait for a person/);
    expect(screen.getAllByRole("link", { name: "SDS-1.2" })[0]?.getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
    expect(screen.getAllByRole("button", { name: /^Continue:/ })).toHaveLength(1);
  });

  it("shows that a run from before an update has ended, and why", async () => {
    const calls = core("compliance_manager", {
      ...on(),
      ...runs(run({ status: "interrupted", endedAt: null, endReason: "reported" })),
      [`POST ${RUNS}/r-1/resume`]: { status: 409, json: { title: "Conflict", code: "GRAPH_VERSION_CHANGED" } },
    });
    open(`${BASE}/ai`);
    const button = await screen.findByRole("button", { name: /^Continue:/ });
    Object.assign(calls.routes, runs(run({ status: "failed" })));
    fireEvent.click(button);
    expect((await screen.findByRole("alert")).textContent).toContain("start the AI again");
    await waitFor(() => {
      expect(screen.queryByRole("button", { name: /^(Continue|Stop):/ })).toBeNull();
    });
    expect(screen.getByRole("alert").textContent).toContain("start the AI again");
  });

  it("offers an auditor nothing to press", async () => {
    core("readonly_auditor", { ...on(), ...runs(run({ status: "running", endedAt: null })) });
    open(`${BASE}/ai`);
    await screen.findByText(/: Working/);
    expect(within(screen.getByRole("main")).queryAllByRole("button")).toEqual([]);
  });

  it("says that nothing was started when the AI cannot be reached", async () => {
    core("compliance_manager", {
      ...on(),
      ...runs(),
      [`POST ${RUNS}`]: { status: 503, json: { code: "AI_RUNTIME_UNAVAILABLE", title: "x", status: 503 } },
    });
    open(`${BASE}/ai`);
    fireEvent.click(await screen.findByRole("button", { name: "Let the AI read the evidence" }));
    expect((await screen.findByRole("alert")).textContent).toContain("Nothing was started");
  });
});

describe("what the AI says about a requirement", () => {
  it("shows both opinions as text, what the rules made of it, and the passages", async () => {
    const calls = core("compliance_manager", {
      ...on(),
      ...EVIDENCE,
      ...DETAIL,
      ...said(JUDGEMENT, SECOND, ANSWERS, MEASURE),
      [`POST ${RUNS}`]: { status: 201, json: run().run },
    });
    open(`${BASE}/requirements/SDS-1.2`);
    const panel = await screen.findByRole("region", { name: "What the AI says" });
    expect(panel.querySelector("img, a, [onerror]")).toBeNull();
    expect(panel.textContent).toContain(HOSTILE);
    expect(panel.textContent).toContain("After the platform’s rules: Insufficient evidence");
    expect(panel.textContent).toContain("All keys were reviewed. (page 2)");
    expect(panel.textContent).toContain("SDS-1.1.a: not shown by the evidence. No date is given.");
    expect(panel.textContent).toContain("It disagrees with the result: Satisfied");
    expect(panel.textContent).toContain("counts for nothing until a person has decided");
    expect(screen.getByRole("link", { name: "Suggested answers for key-review.csv" })).toBeTruthy();
    await accessible();
    click("Ask the AI for a second opinion");
    await screen.findByText("The AI has started.");
    expect(calls.posts(RUNS)[0]?.body).toEqual({ graph: "verification", requirementId: "SDS-1.2" });
  });
});

it("shows in one place how the result came about, and what the AI would collect and test", async () => {
  const detail = DETAIL[`GET ${ONE}`]?.json;
  core("internal_assessor", {
    ...on(),
    ...EVIDENCE,
    [`GET ${ONE}`]: {
      json: {
        ...detail,
        rules: [
          { ruleId: "R-1", ruleVersion: "1.0.0", ruleType: "evidence_sufficiency", result: "not_evaluable", reason: "No answer yet" },
          { ruleId: "R-2", ruleVersion: "1.0.0", ruleType: "applicability", result: "applicable", reason: null },
        ],
      },
    },
    ...said(
      JUDGEMENT,
      SECOND,
      result("evidence_plan", { items: [{ definitionId: "SDS-EV-KEYREV", components: ["Key store"], reason: HOSTILE }] }),
      result("test_plan", { tests: [{ testId: "SDS-T-TLS", reason: "It shows the encryption.", needed: false, available: true }] }),
    ),
  });
  open(`${BASE}/requirements/SDS-1.2`);
  const came = await screen.findByRole("region", { name: "How the result came about" });
  await waitFor(() => {
    expect(came.textContent).toContain("The AI’s judgementSatisfied");
  });
  expect(came.textContent).toContain("The fixed rules todayNot evaluable (No answer yet)");
  expect(came.textContent).toContain("One key is missing.");
  expect(came.textContent).toContain("A person’s decisionNone yet");
  const plan = screen.getByRole("region", { name: "What the AI would collect and test" });
  expect(plan.textContent).toContain("Evidence SDS-EV-KEYREV from Key store.");
  expect(plan.textContent).toContain(HOSTILE);
  expect(plan.textContent).toContain("Test SDS-T-TLS (the standard does not ask for it here).");
  expect(plan.textContent).toContain("starts no test");
  expect(plan.querySelector("img, a, button, [onerror]")).toBeNull();
  await accessible();
});

it("says when the AI read an earlier version of the evidence", async () => {
  core("compliance_manager", { ...on(), ...EVIDENCE, ...DETAIL, ...said({ ...JUDGEMENT, current: false }, SECOND) });
  open(`${BASE}/requirements/SDS-1.2`);
  await screen.findByRole("region", { name: "What the AI says" });
  expect(screen.getAllByText(/evidence was replaced after the AI read it/)).toHaveLength(1);
  const came = await screen.findByRole("region", { name: "How the result came about" });
  expect(came.textContent).toContain("Satisfied (about an earlier version of the evidence)");
});

it("does not say that there is nothing when it could not be loaded", async () => {
  core("internal_assessor", { ...on(), ...EVIDENCE, ...DETAIL, [`GET ${ONE}/ai-results`]: { status: 500, json: {} } });
  open(`${BASE}/requirements/SDS-1.2`);
  await screen.findByRole("heading", { level: 1 });
  await waitFor(() => {
    expect(screen.getAllByRole("alert").length).toBeGreaterThan(0);
  });
  expect(screen.queryByRole("region", { name: "How the result came about" })).toBeNull();
});

describe("a suggested answer", () => {
  const address = `${BASE}/requirements/SDS-1.2/evidence/v-1`;
  const SAVE = "/evidence/records/v-1/readings";

  it("counts only after an assessor took it over, checked and saved it", async () => {
    const calls = core("internal_assessor", {
      ...on(),
      ...EVIDENCE,
      ...said(ANSWERS),
      [`POST ${SAVE}`]: { status: 201, json: { readingId: "g-1", reopened: [] } },
    });
    open(address);
    const suggestion = await screen.findByRole("region", { name: /^Suggestion of the AI/ });
    expect(suggestion.textContent).toContain("Were all encryption keys reviewed? No");
    expect(suggestion.textContent).toContain("The review was not done. (page 2)");
    // Nothing is filled in before somebody decides.
    expect((screen.getByLabelText("Were all encryption keys reviewed?") as unknown as HTMLSelectElement).value).toBe("");
    click(/^Show page 2/);
    await screen.findByText("second");
    click("Take over");
    expect(calls.calls.filter((c) => c.method === "POST")).toEqual([]);
    expect((screen.getByLabelText("Date the evidence is from") as unknown as HTMLInputElement).value).toBe("2026-12-01");
    await accessible();
    fireEvent.click(screen.getByLabelText("I read the document"));
    click("Save the answers");
    await screen.findByText("Your answers are saved.");
    expect(calls.posts(SAVE)[0]?.body).toMatchObject({ answers: { performed: false }, suggestionId: "s-answers" });
  });

  it("is not named when the assessor answers alone", async () => {
    const calls = core("internal_assessor", {
      ...on(),
      ...EVIDENCE,
      ...said(ANSWERS),
      [`POST ${SAVE}`]: { status: 201, json: { readingId: "g-1", reopened: [] } },
    });
    open(address);
    await screen.findByRole("region", { name: /^Suggestion of the AI/ });
    fill("Were all encryption keys reviewed?", "true");
    fill("Date the evidence is from", "2026-12-01");
    fireEvent.click(screen.getByLabelText("I read the document"));
    click("Save the answers");
    await screen.findByText("Your answers are saved.");
    expect(calls.posts(SAVE)[0]?.body).not.toHaveProperty("suggestionId");
  });

  it("disappears when it is rejected", async () => {
    const calls = core("internal_assessor", {
      ...on(),
      ...EVIDENCE,
      ...said(ANSWERS),
      "POST /ai-suggestions/s-answers/reject": { json: { suggestionId: "s-answers", status: "rejected" } },
    });
    open(address);
    await screen.findByRole("region", { name: /^Suggestion of the AI/ });
    Object.assign(calls.routes, said());
    click("Reject");
    await waitFor(() => {
      expect(screen.queryByRole("region", { name: /^Suggestion of the AI/ })).toBeNull();
    });
  });

  it("for an older version of the file is not shown", async () => {
    core("internal_assessor", { ...on(), ...EVIDENCE, ...said({ ...ANSWERS, evidenceVersion: 7 }) });
    open(address);
    await screen.findByRole("button", { name: "Save the answers" });
    expect(screen.queryByRole("region", { name: /^Suggestion of the AI/ })).toBeNull();
  });
});

describe("a suggested measure", () => {
  it("fills the form, which a person completes and saves", async () => {
    const PLAN = "/findings/av-1:SDS-1.2/remediations";
    const calls = core("compliance_manager", {
      ...on(),
      ...said(MEASURE),
      "GET /assessments/a-1/remediation-owners": { json: { items: [{ userId: "p-9", email: "owner@one.example.test" }] } },
    });
    open(`${BASE}/gaps/${encodeURIComponent("av-1:SDS-1.2")}/measure`);
    await screen.findByRole("region", { name: "Suggested by the AI" });
    click("Take over");
    expect((await screen.findByLabelText("What is to be done") as unknown as HTMLTextAreaElement).value).toBe("Review all keys");
    await accessible();
    fill("Affected components, one per line", "payment-api");
    fill("Responsible person", "p-9");
    fill("Due date", "2099-01-01");
    click("Save the measure");
    await waitFor(() => {
      const sent = calls.calls.find((c) => c.method === "POST" && decodeURIComponent(c.path) === PLAN);
      expect(sent?.body).toMatchObject({ priority: "high", suggestionId: "s-measure" });
    });
  });
});

describe("a review of an AI result", () => {
  it("shows the opinions with their passages", async () => {
    core("internal_assessor", {
      ...on(),
      ...said(JUDGEMENT),
      "GET /reviews/w-1": {
        json: {
          task: {
            reviewId: "w-1",
            kind: "finding_acceptance",
            status: "open",
            subjectRef: "SDS-1.2",
            assessmentId: "a-1",
            assessmentName: "Yearly check",
            organizationId: ORG,
            dueAt: "2026-12-31T10:00:00Z",
            etag: '"w-1"',
          },
          title: "Review keys annually",
          details: [
            { name: "requirement", value: "SDS-1.2" },
            { name: "source", value: "ai" },
          ],
          requestedBy: "manager@one.example.test",
          requestedByMe: false,
          systemRaised: false,
          assignedToMe: false,
          myUserId: "p-1",
          refusal: null,
          decision: null,
          comment: null,
          decidedBy: null,
          decidedAt: null,
          requestedChanges: [],
        },
      },
    });
    open("/reviews/w-1");
    const panel = await screen.findByRole("region", { name: "What the AI says" });
    expect(panel.textContent).toContain("All keys were reviewed. (page 2)");
    expect(screen.getByRole("link", { name: "See the requirement" })).toBeTruthy();
    await accessible();
  });
});

describe("the AI leads", () => {
  const LEADS = "/assessments/a-1/ai-lead";
  const led = (changes: object = {}) => ({
    [`GET ${LEADS}`]: { json: { ...LEAD, led: true, ledByMe: true, since: "2027-01-02T10:00:00Z", waiting: "ai_working", ...changes } },
  });
  const section = async () => within(await screen.findByRole("region", { name: "Let the AI lead" }));

  it("only after a compliance manager switched it on, and until they switch it off", async () => {
    const calls = core("compliance_manager", { ...on(), ...runs(), [`POST ${LEADS}`]: { json: LEAD } });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText("Off.")).toBeTruthy();
    expect(lead.getByText(/you cannot accept its results yourself/)).toBeTruthy();
    Object.assign(calls.routes, led());
    click("Switch on");
    expect(await lead.findByText("The AI is working. Nothing to do for you.")).toBeTruthy();
    expect(lead.queryByRole("button", { name: "Switch on" })).toBeNull();
    await accessible();
    Object.assign(calls.routes, { [`GET ${LEADS}`]: { json: LEAD } });
    click("Switch off");
    expect(await lead.findByText("Off.")).toBeTruthy();
    expect(calls.posts(LEADS).map((c) => c.body)).toEqual([{ led: true }, { led: false }]);
  });

  it("names what has no second opinion, and why something is left to a person", async () => {
    const progress = { ...LEAD.progress, withoutOpinion: ["SDS-1.1"] };
    core("compliance_manager", { ...on(), ...runs(), ...led({ waiting: "money_limit", progress }) });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText(/The money for the AI is used up/)).toBeTruthy();
    expect(lead.getByText("Without a second opinion (1)")).toBeTruthy();
    expect(lead.getByText(/the AI found that a person has to judge it/)).toBeTruthy();
  });

  it("says what it waits for, as text, and where to go on", async () => {
    core("compliance_manager", { ...on(), ...runs(), ...led({ waiting: "conditions", waitingStep: "scope_review", messages: [HOSTILE] }) });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText(HOSTILE)).toBeTruthy();
    expect(lead.getByRole("link", { name: "Go to the overview" }).getAttribute("href")).toBe(BASE);
  });

  it("accounts for every requirement and names those left to a person", async () => {
    core("compliance_manager", { ...on(), ...runs(), ...led({ waiting: "unassessed" }) });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText("All together")).toBeTruthy();
    expect(lead.getByRole("link", { name: "SDS-1.2", hidden: true }).getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
  });

  it("is taken over from a colleague, not switched on a second time", async () => {
    core("compliance_manager", { ...on(), ...runs(), ...led({ ledByMe: false, waiting: "rights_missing" }) });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByRole("button", { name: "Take over in my name" })).toBeTruthy();
    expect(lead.getByText(/may no longer do these steps/)).toBeTruthy();
  });

  it("tells a product owner who can switch it on, and as whom they are signed in", async () => {
    core("product_owner", { ...on(), ...runs() });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(
      await lead.findByText("Only these roles can switch this on: Compliance manager. You are signed in as: Product owner."),
    ).toBeTruthy();
    expect(lead.queryByRole("button")).toBeNull();
    await accessible();
  });

  it.each(["product_owner", "compliance_manager"])("tells a %s that no AI service is connected, and sends them to nobody", async (role) => {
    core(role, { ...on(), ...runs(), [`GET ${LEADS}`]: { json: { ...LEAD, available: false } } });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText(/no AI service is connected/)).toBeTruthy();
    expect(lead.queryByText(/Only these roles/)).toBeNull();
    expect(lead.queryByRole("button")).toBeNull();
  });

  it("offers others nothing to press", async () => {
    core("readonly_auditor", { ...on(), ...runs(), ...led({ ledByMe: false }) });
    open(`${BASE}/ai`);
    const lead = await section();
    expect(await lead.findByText("On")).toBeTruthy();
    expect(lead.queryByRole("button")).toBeNull();
  });
});
