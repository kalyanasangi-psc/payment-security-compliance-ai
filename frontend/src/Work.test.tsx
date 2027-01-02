import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import examples from "../../documentation/architecture/api/step-up-digest-examples.json";
import { forgetSession } from "./api/client";
import { digest } from "./api/passkey";
import { encodeId } from "./screens/ids";
import { ASSESSMENT, ORG, PASSKEY, progress, REQUIREMENT, RESULTS, step } from "./test/core";
import { accessible, assertion, ASSERTION, challenge, click, core, fill, open, passkeys, signedWhatWasSent } from "./test/page";
import { known } from "./ui/reasons";

const BASE = `/organizations/${ORG}/assessments/a-1`;
const ONE = "/assessments/a-1/requirements/SDS-1.2";
const NO_REASON = { requestedBy: "manager@one.example.test", requestedByMe: false, systemRaised: false, assignedToMe: false, myUserId: "u-9", requestedChanges: [] };

const inState = (lifecycleState: string) => ({ "GET /assessments/a-1": { json: { ...ASSESSMENT, lifecycleState } } });

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("what a passkey confirms", () => {
  it.each(examples.cases)("$action has the digest that Core computes", async ({ digest: expected, body, ...subject }) => {
    expect(await digest(subject, body)).toBe(expected);
  });
});

describe("an id in an address", () => {
  it.each([
    ["SDS-1.1", "SDS-1.1"],
    ["a/../b?c#d", "a%2F..%2Fb%3Fc%23d"],
    ["..", "-"],
    [".", "-"],
    ["", "-"],
  ])("%s", (id, encoded) => {
    expect(encodeId(id)).toBe(encoded);
    expect(new URL(`/api/v1/x/${encodeId(id)}/y`, "http://localhost").pathname).toBe(`/api/v1/x/${encoded}/y`);
  });
});

describe("reasons", () => {
  it("every guard of Core has a plain text", () => {
    const guards: Record<string, string> = import.meta.glob(
      "../../backend/src/main/java/com/psc/core/transition/internal/guard/*.java",
      { query: "?raw", import: "default", eager: true },
    );
    const codes = new Set(Object.values(guards).flatMap((text) => text.match(/"(GUARDRAIL|TEXT)_[A-Z0-9_]+"/g) ?? []));
    expect(codes.size).toBeGreaterThan(30);
    // These carry a number and are shown as Core words them.
    const counted = ["APPLICABILITY_UNDETERMINED", "NOT_APPLICABLE_PENDING", "CONDITIONAL_APPLICABILITY", "COVERAGE_INCOMPLETE", "REVIEWS_PENDING"];
    const missing = [...codes]
      .map((c) => c.replaceAll('"', ""))
      .filter((c) => known(c) === undefined && !counted.some((n) => c === `GUARDRAIL_G12_${n}`));
    expect(missing).toEqual([]);
  });
});

describe("the next steps", () => {
  const BLOCKED = { code: "LIFECYCLE_NO_SCOPE_DECISIONS", message: "Propose at least one scope decision first" };

  it("say what is missing, and move on in the state that was read", async () => {
    const calls = core("compliance_manager", {
      ...inState("scoping"),
      "GET /assessments/a-1/progress": progress("scoping", step("scope_review", BLOCKED), step("discovery")),
      "POST /assessments/a-1/lifecycle-transitions": { json: ASSESSMENT },
    });
    open(BASE);
    expect(await screen.findByText(BLOCKED.message)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /Scope review/ })).toBeNull();
    await accessible();
    click("Continue with: Discovery");
    await waitFor(() => {
      expect(calls.posts("/assessments/a-1/lifecycle-transitions")).toHaveLength(1);
    });
    const [sent] = calls.posts("/assessments/a-1/lifecycle-transitions");
    expect(sent?.body).toEqual({ to: "discovery" });
    expect(sent?.headers.get("If-Match")).toBe(ASSESSMENT.etag);
  });

  it("offer auditors nothing to press", async () => {
    core("readonly_auditor");
    open(BASE);
    expect(await screen.findByText("Ready for: Reporting")).toBeTruthy();
    expect(screen.queryByRole("button", { name: /Continue|Cancel/ })).toBeNull();
    expect(screen.queryByRole("link", { name: "Reviews" })).toBeNull();
  });

  it("tell a product owner once who starts a step", async () => {
    core("product_owner", {
      ...inState("scope_review"),
      "GET /assessments/a-1/progress": progress("scope_review", step("scoping"), step("discovery")),
    });
    open(BASE);
    expect(await screen.findByText("Ready for: Discovery")).toBeTruthy();
    expect(
      screen.getByText(
        "Only these roles can start a step by hand: Administrator, Compliance manager, Internal assessor. You are signed in as: Product owner.",
      ),
    ).toBeTruthy();
    await accessible();
  });

  it("tell others who completes the assessment", async () => {
    core("internal_assessor", {
      ...inState("final_review"),
      "GET /assessments/a-1/progress": progress("final_review", step("approved_readiness")),
    });
    open(BASE);
    expect(await screen.findByText(/^Only these roles can complete the assessment: .*Compliance manager\./)).toBeTruthy();
  });

  it("cancel only after a second look and with a reason", async () => {
    const calls = core("org_admin", { "POST /assessments/a-1/lifecycle-transitions": { json: ASSESSMENT } });
    open(BASE);
    fireEvent.click(await screen.findByRole("button", { name: "Cancel this assessment…" }));
    expect(calls.posts("/assessments/a-1/lifecycle-transitions")).toHaveLength(0);
    fill("Why it is cancelled", "Product was sold");
    await accessible();
    click("Cancel the assessment for good");
    await waitFor(() => {
      expect(calls.posts("/assessments/a-1/lifecycle-transitions")[0]?.body).toEqual({
        to: "cancelled",
        rationale: "Product was sold",
      });
    });
  });

  it("complete with a passkey for exactly this state", async () => {
    passkeys();
    const calls = core("org_admin", {
      ...challenge,
      ...inState("final_review"),
      "GET /assessments/a-1/progress": progress("final_review", step("approved_readiness"), step("collection")),
      "POST /assessments/a-1/completion": { json: ASSESSMENT },
    });
    open(BASE);
    expect(await screen.findByText(/This is not a certification\./)).toBeTruthy();
    expect(screen.getByText("Insufficient evidence: 2")).toBeTruthy();
    await accessible();
    click("Confirm with your passkey");
    await waitFor(() => {
      expect(calls.posts("/assessments/a-1/completion")).toHaveLength(1);
    });
    const sent = await signedWhatWasSent(calls, "/assessments/a-1/completion", {
      action: "requestCompletion",
      resourceType: "assessment",
      resourceId: "a-1",
    });
    // Exactly the results that were shown.
    expect(sent?.body).toEqual({ resultsFingerprint: RESULTS.fingerprint });
  });
});

describe("the scope", () => {
  const PROPOSE = "/assessments/a-1/scope-decisions";
  const KINDS = "GET /assessments/a-1/scope-categories";
  const DECLARED = {
    json: [
      { categoryId: "till", label: "Till", decision: "in" },
      { categoryId: "unclear", label: "Not clear yet", decision: "in" },
      { categoryId: "outside", label: "Outside the shop", decision: "out" },
    ],
  };
  const kinds = () => [...screen.getByLabelText<HTMLSelectElement>("Kind").options].map((o) => o.text);
  const OUT = {
    scopeDecisionId: "s-1",
    componentRef: "marketing-site",
    category: "outside",
    categoryLabel: "Outside the shop",
    decision: "out",
    justification: "Only <b>marketing</b>",
    source: "human",
    approvalState: "rejected",
    reviewId: "v-1",
    evidenceIds: [],
  };

  it("shows a rejected exclusion and lets it be decided again", async () => {
    const calls = core("compliance_manager", {
      ...inState("scoping"), [KINDS]: DECLARED,
      [`GET ${PROPOSE}`]: { json: [OUT] },
      [`POST ${PROPOSE}`]: { status: 201, json: { ...OUT, approvalState: "pending" } },
    });
    open(`${BASE}/scope`);
    const row = (await screen.findByRole("rowheader", { name: /marketing-site/ })).closest("tr") as HTMLElement;
    expect(within(row).getByText("Rejected")).toBeTruthy();
    // Text of colleagues is text, never markup.
    expect(within(row).getByText("Only <b>marketing</b>")).toBeTruthy();
    expect(within(row).getByRole("link", { name: "See the review of marketing-site" }).getAttribute("href")).toBe("/reviews/v-1");
    fireEvent.click(await screen.findByRole("button", { name: "Decide again on marketing-site" }));
    fill("Reason", "No card data and no way to it");
    await accessible();
    click("Save");
    expect(await screen.findByText(/waiting for the approval of a second person/)).toBeTruthy();
    expect(screen.getByLabelText<HTMLInputElement>("Component").value).toBe("");
    expect(calls.posts(PROPOSE)[0]?.body).toEqual({
      componentRef: "marketing-site",
      category: "outside",
      decision: "out",
      justification: "No card data and no way to it",
    });
  });

  it("offers the kinds of the standard that go with the decision", async () => {
    core("compliance_manager", { ...inState("scoping"), [`GET ${PROPOSE}`]: { json: [OUT] }, [KINDS]: DECLARED });
    open(`${BASE}/scope`);
    await screen.findByRole("button", { name: "Save" });
    expect(screen.getByText("Outside the shop")).toBeTruthy();
    expect(screen.queryByLabelText("Kind")).toBeNull();
    fill("Decision", "in");
    expect(kinds()).toEqual(["Choose…", "Till", "Not clear yet"]);
    fill("Kind", "unclear");
    // What still has to be investigated does not stay chosen for an exclusion.
    fill("Decision", "out");
    expect(kinds()).toEqual(["Choose…", "Outside the shop"]);
    expect(screen.getByLabelText<HTMLSelectElement>("Kind").value).toBe("");
  });

  it("does not choose a kind that means something else now", async () => {
    const earlier = { ...OUT, category: "till", categoryLabel: "An earlier word", decision: "in", approvalState: "not_required", reviewId: null };
    core("compliance_manager", { ...inState("scoping"), [`GET ${PROPOSE}`]: { json: [earlier] }, [KINDS]: DECLARED });
    open(`${BASE}/scope`);
    fireEvent.click(await screen.findByRole("button", { name: "Decide again on marketing-site" }));
    await waitFor(() => {
      expect(screen.getByLabelText<HTMLInputElement>("Component").value).toBe("marketing-site");
    });
    expect(screen.getByLabelText<HTMLSelectElement>("Kind").value).toBe("");
  });

  it("asks for no kind where the standard has none, and still reads earlier decisions", async () => {
    const earlier = { ...OUT, category: "cde", categoryLabel: "An earlier word", decision: "in", approvalState: "not_required", reviewId: null };
    const none = { ...earlier, scopeDecisionId: "s-3", componentRef: "wiki", category: null, categoryLabel: null };
    const calls = core("compliance_manager", {
      ...inState("scoping"),
      [`GET ${PROPOSE}`]: { json: [earlier, none] },
      [KINDS]: { json: [] },
      [`POST ${PROPOSE}`]: { status: 201, json: none },
    });
    open(`${BASE}/scope`);
    expect(await screen.findByText("An earlier word")).toBeTruthy();
    fireEvent.click(await screen.findByRole("button", { name: "Decide again on marketing-site" }));
    await waitFor(() => {
      expect(screen.getByLabelText<HTMLInputElement>("Component").value).toBe("marketing-site");
    });
    expect(screen.queryByLabelText("Kind")).toBeNull();
    await accessible();
    click("Save");
    await screen.findByText(/is in scope\./);
    expect(calls.posts(PROPOSE)[0]?.body).toEqual({
      componentRef: "marketing-site",
      decision: "in",
      justification: "Only <b>marketing</b>",
    });
  });

  it("says which decisions the AI wrote, and a person confirms one", async () => {
    const ai = { ...OUT, scopeDecisionId: "s-2", componentRef: "vault", decision: "in", source: "ai" };
    const calls = core("compliance_manager", {
      ...inState("scoping"), [KINDS]: DECLARED, [`GET ${PROPOSE}`]: { json: [OUT, ai] },
      [`POST ${PROPOSE}`]: { status: 201, json: { ...ai, source: "human" } },
    });
    open(`${BASE}/scope`);
    const row = async (name: RegExp) => (await screen.findByRole("rowheader", { name })).closest("tr") as HTMLElement;
    expect(within(await row(/vault/)).getByText(/Written by the AI/)).toBeTruthy();
    expect(within(await row(/marketing-site/)).queryByText(/Written by the AI/)).toBeNull();
    expect(within(await row(/vault/)).getByText("A person has to confirm this")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Confirm that marketing-site is in scope" })).toBeNull();
    await accessible();
    click("Confirm that vault is in scope");
    await screen.findByText("You confirmed that “vault” is in scope.");
    expect(calls.posts(PROPOSE)[0]?.body).toMatchObject({
      componentRef: "vault", decision: "in", justification: ai.justification,
    });
  });

  it("explains a refusal and keeps what was typed", async () => {
    core("product_owner", {
      ...inState("scope_review"), [KINDS]: DECLARED,
      [`POST ${PROPOSE}`]: {
        status: 422,
        json: {
          title: "Rejected",
          code: "TEXT_PROHIBITED_DATA",
          violations: [{ code: "TEXT_PROHIBITED_DATA", message: "technical" }],
        },
      },
    });
    open(`${BASE}/scope`);
    await screen.findByRole("button", { name: "Save" });
    fill("Component", "payment-api");
    fill("Decision", "in");
    fill("Kind", "till");
    fill("Reason", "It stores data");
    click("Save");
    expect((await screen.findByRole("alert")).textContent).toContain("data that must not be stored");
    expect(screen.getByLabelText<HTMLTextAreaElement>("Reason").value).toBe("It stores data");
  });

  const FILE = {
    uploadId: "u-1", fileName: "network-plan.pdf", contentType: "application/pdf", sizeBytes: 1, requirementIds: ["SDS-1.1"],
    stage: "accepted", evidenceId: "e-1", uploadedBy: "p-1", uploadedByMe: true, createdAt: "2027-01-01T00:00:00Z",
    collected: false, replaced: false,
  };
  const FILES = {
    "GET /assessments/a-1/evidence-uploads?limit=200": {
      json: { items: [FILE, { ...FILE, uploadId: "u-2", fileName: "old.pdf", evidenceId: "e-2", replaced: true }], nextCursor: null },
    },
  };

  it("sends the evidence of an exclusion with it, and only current files are offered", async () => {
    const calls = core("compliance_manager", {
      ...inState("scoping"), ...FILES, [KINDS]: { json: [] },
      [`POST ${PROPOSE}`]: { status: 201, json: { ...OUT, approvalState: "pending" } },
    });
    open(`${BASE}/scope`);
    await screen.findByRole("button", { name: "Save" });
    fill("Component", "marketing-site");
    fill("Decision", "out");
    fill("Reason", "No way to the shop");
    expect(screen.queryByLabelText("old.pdf")).toBeNull();
    fireEvent.click(await screen.findByLabelText("network-plan.pdf"));
    await accessible();
    click("Save");
    await screen.findByText(/waiting for the approval/);
    expect(calls.posts(PROPOSE)[0]?.body).toEqual({
      componentRef: "marketing-site", decision: "out", justification: "No way to the shop", evidenceIds: ["e-1"],
    });
  });

  it("attaches evidence to an approved exclusion, whatever the stage", async () => {
    const calls = core("security_manager", {
      ...inState("collection"), ...FILES,
      [`GET ${PROPOSE}`]: { json: [{ ...OUT, approvalState: "accepted", connectedInScope: ["shop"], dataTypes: ["personal_data"] }] },
      [`POST ${PROPOSE}/s-1/evidence`]: { json: OUT },
    });
    open(`${BASE}/scope`);
    fireEvent.click(await screen.findByRole("button", { name: "Attach evidence to marketing-site" }));
    expect(screen.getByText("Connected with shop (in scope)")).toBeTruthy();
    fireEvent.click(screen.getByLabelText("network-plan.pdf"));
    await accessible();
    click("Attach");
    expect(await screen.findByText(/confirms again that “marketing-site”/)).toBeTruthy();
    expect(calls.posts(`${PROPOSE}/s-1/evidence`)[0]?.body).toEqual({ evidenceIds: ["e-1"] });
  });

  it("shows what a change concerns before it is taken over", async () => {
    const changed = {
      json: {
        architecture: { architectureVersionId: "av-1", versionNo: 1 },
        latestArchitecture: { architectureVersionId: "av-2", versionNo: 2 },
        current: false, changedFacts: ["manages_keys"], affectedComponents: ["orders"],
        affectedScopeDecisions: [{ scopeDecisionId: "s-9", componentRef: "orders-db", decision: "in" }],
        affectedRequirements: ["SDS-1.1"], undecidedComponents: ["wiki"],
      },
    };
    const calls = core("product_owner", {
      ...inState("planning"), "GET /assessments/a-1/profile": changed, "POST /assessments/a-1/profile": changed,
    });
    open(`${BASE}/scope`);
    await screen.findByRole("heading", { name: "Something changed" });
    for (const text of ["Version 2 instead of 1", "Manages keys", "orders-db", "SDS-1.1", "Still to decide: wiki"]) {
      expect(screen.getByText(text)).toBeTruthy();
    }
    await accessible();
    click("Take the change over");
    await screen.findByText(/now with the reviewers/);
    expect(calls.posts("/assessments/a-1/profile")[0]?.body).toEqual({ architectureVersionId: "av-2" });
    cleanup();
    core("internal_assessor", { ...inState("planning"), "GET /assessments/a-1/profile": changed });
    open(`${BASE}/scope`);
    await screen.findByText(/A compliance manager or product owner/);
    expect(screen.queryByRole("button", { name: "Take the change over" })).toBeNull();
  });

  it("is closed outside the scoping stages and for people without the role", async () => {
    core("compliance_manager", { [`GET ${PROPOSE}`]: { json: [OUT] } });
    open(`${BASE}/scope`);
    expect(await screen.findByText(/while the assessment is in/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Save" })).toBeNull();
    cleanup();
    core("evidence_contributor", { ...inState("scoping"), [KINDS]: DECLARED, [`GET ${PROPOSE}`]: { json: [OUT] } });
    open(`${BASE}/scope`);
    await screen.findByRole("rowheader", { name: /marketing-site/ });
    expect(screen.queryByRole("button", { name: /Save|Decide/ })).toBeNull();
    expect(screen.queryByRole("link", { name: "See the review of marketing-site" })).toBeNull();
  });
});

describe("requirements", () => {
  const detail = (changes: object = {}) => ({
    status: REQUIREMENT,
    title: REQUIREMENT.title,
    text: "Encryption keys are reviewed at least annually.",
    procedures: [{ procedureId: "SDS-1.2.a", procedureTypes: ["interview", "document_review"] }],
    proposals: [],
    rules: [],
    changes: [],
    ...changes,
  });
  const NOT_APPLICABLE = {
    proposalId: "p-1",
    dimension: "applicability",
    proposedValue: "not_applicable",
    resultingValue: "not_applicable_pending_approval",
    verdict: "escalated",
    rationale: "No keys are used",
    source: "human",
    author: "manager@one.example.test",
    byMe: false,
    reviewId: "v-1",
    createdAt: "2026-12-28T10:00:00Z",
  };

  it("can be filtered", async () => {
    const other = { ...REQUIREMENT, requirementId: "SDS-1.1", title: "Encrypt demo data", critical: true, applicability: "applicable" };
    core("internal_assessor", {
      "GET /assessments/a-1/requirements?limit=200": { json: { items: [other, REQUIREMENT], nextCursor: null } },
    });
    open(`${BASE}/requirements`);
    expect(await screen.findByText("2 of 2 requirements")).toBeTruthy();
    expect(screen.getByText("Critical")).toBeTruthy();
    fill("Applicability", "applicable");
    expect(screen.getByText("1 of 2 requirements")).toBeTruthy();
    expect(screen.queryByRole("link", { name: /SDS-1\.2/ })).toBeNull();
    fill("Applicability", "");
    expect(screen.getByRole("link", { name: /SDS-1\.2/ }).getAttribute("href")).toBe(`${BASE}/requirements/SDS-1.2`);
  });

  it("send “not applicable” to a second person and say so", async () => {
    const calls = core("compliance_manager", {
      [`GET ${ONE}`]: { json: detail() },
      [`POST ${ONE}/proposals`]: {
        json: {
          verdict: "escalated",
          resultingValue: "not_applicable_pending_approval",
          reviewId: "v-1",
          violations: [{ code: "GUARDRAIL_G7_APPROVAL_REQUIRED", message: "technical" }],
        },
      },
    });
    open(`${BASE}/requirements/SDS-1.2`);
    expect(await screen.findByText("Encryption keys are reviewed at least annually.")).toBeTruthy();
    expect(screen.getByText("SDS-1.2.a: interview, document review")).toBeTruthy();
    await screen.findByRole("button", { name: "Save" });
    fill("Applicability", "not_applicable");
    expect(screen.getByText("A second person has to approve this.")).toBeTruthy();
    fill("Reason", "No keys are used");
    await accessible();
    calls.routes[`GET ${ONE}`] = {
      json: detail({
        status: { ...REQUIREMENT, applicability: "not_applicable_pending_approval" },
        proposals: [NOT_APPLICABLE],
      }),
    };
    click("Save");
    expect(await screen.findByText(/Saved: Not applicable, waiting for approval/)).toBeTruthy();
    expect(screen.getByText(/A second person has to approve that the requirement does not apply/)).toBeTruthy();
    const [sent] = calls.posts(`${ONE}/proposals`);
    expect(sent?.headers.get("If-Match")).toBe(REQUIREMENT.etag);
    expect(await screen.findByRole("heading", { name: "Proposals and reasons" })).toBeTruthy();
    expect(screen.getByText("No keys are used")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Save" })).toBeNull();
    expect(screen.getByRole("link", { name: "See the review" }).getAttribute("href")).toBe("/reviews/v-1");
    await accessible();
  });

  it("without permission to show the text, or in a closed version", async () => {
    core("compliance_manager", {
      [`GET ${ONE}`]: { json: detail({ text: null, status: { ...REQUIREMENT, critical: true } }) },
      "GET /assessments/a-1": { json: { ...ASSESSMENT, immutable: true } },
    });
    open(`${BASE}/requirements/SDS-1.2`);
    expect(await screen.findByText(/may not be shown here/)).toBeTruthy();
    expect(screen.getByText(/once a second assessor/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Save" })).toBeNull();
  });

  it("that does not exist has a heading and an explanation", async () => {
    core("compliance_manager");
    open(`${BASE}/requirements/SDS-1.2`);
    expect((await screen.findByRole("alert")).textContent).toContain("does not exist");
    expect(screen.getByRole("heading", { level: 1 }).textContent).toBe("Requirement");
  });
});

describe("reviews", () => {
  const TASK = {
    reviewId: "v-1",
    kind: "scope_approval",
    subjectRef: "s-1",
    subject: "marketing-site",
    status: "open",
    assessmentId: "a-1",
    assessmentName: "Yearly check",
    organizationId: ORG,
    assigneeUserId: null,
    createdAt: "2026-12-20T10:00:00Z",
    dueAt: "2026-12-21T10:00:00Z",
    expiresAt: "2026-12-21T10:00:00Z",
    overdue: true,
    etag: '"rt-3"',
  };
  const review = (changes: object = {}, task: object = {}) => ({
    json: {
      ...NO_REASON,
      task: { ...TASK, ...task },
      title: "marketing-site",
      details: [
        { name: "category", value: "Outside the shop" },
        { name: "decision", value: "out" },
        { name: "reason", value: "out" },
      ],
      refusal: null,
      decision: null,
      comment: null,
      decidedBy: null,
      decidedAt: null,
      ...changes,
    },
  });
  const DECIDE = "/reviews/v-1/decision";

  it("of a critical result show what is confirmed, and that the AI does not count", async () => {
    core("internal_assessor", {
      "GET /reviews/v-1": review(
        {
          title: "Check the build",
          details: [
            { name: "answers", value: "scan.json, version 1: passed = true" },
            { name: "answers", value: "checks.json, version 2: passed = true" },
            { name: "trust_level", value: "T4_direct_system_api" },
            { name: "ai_opinion", value: "agree" },
            { name: "evidence_state", value: "changed_since" },
            { name: "rules_state", value: "enough" },
          ],
        },
        { kind: "verification_escalation", subjectRef: "SDS-2.2", subject: "SDS-2.2" },
      ),
    });
    open("/reviews/v-1");
    expect(await screen.findByText("Second opinion of the AI (does not count)")).toBeTruthy();
    expect(screen.getByText("Agrees")).toBeTruthy();
    expect(screen.getByText(/checks.json, version 2/)).toBeTruthy();
    expect(screen.getByText(/Changed since the result was proposed/)).toBeTruthy();
    expect(screen.getByText(/on exactly this evidence and these answers/)).toBeTruthy();
    expect(screen.getByRole("link", { name: "See the requirement" })).toBeTruthy();
    await accessible();
  });

  it.each([
    ["no_opinion", /gave no second opinion on its conclusion/],
    ["disagree", /second opinion of the AI disagrees/],
  ])("of an AI conclusion nothing confirmed (%s) say so and ask for a reason", async (value, warning) => {
    core("internal_assessor", {
      "GET /reviews/v-1": review(
        {
          title: "Check the build",
          details: [
            { name: "proposed_value", value: "satisfied" },
            { name: "source", value: "ai" },
            { name: "ai_opinion", value },
          ],
        },
        { kind: "finding_acceptance", subjectRef: "SDS-2.2", subject: "SDS-2.2" },
      ),
    });
    open("/reviews/v-1");
    expect(await screen.findByText(warning)).toBeTruthy();
    fireEvent.click(await screen.findByRole("radio", { name: "Approve" }));
    expect(screen.getByLabelText<HTMLTextAreaElement>("Comment").required).toBe(true);
    await accessible();
  });

  it("are listed with what is overdue", async () => {
    core("internal_assessor", { "GET /reviews": { json: { items: [TASK], nextCursor: null } } });
    open("/reviews");
    const link = await screen.findByRole("link", { name: "Component out of scope: marketing-site" });
    expect(link.getAttribute("href")).toBe("/reviews/v-1");
    expect(screen.getByText("Overdue")).toBeTruthy();
    await accessible();
  });

  it("show what is asked and are decided with a passkey for exactly this decision", async () => {
    passkeys();
    const calls = core("internal_assessor", {
      ...challenge,
      "GET /reviews/v-1": review(),
      [`POST ${DECIDE}`]: { json: { recordedAt: "2026-12-28T10:00:00Z" } },
    });
    open("/reviews/v-1");
    expect(await screen.findByText("Outside the shop")).toBeTruthy();
    // A code becomes text; what a colleague wrote stays as it is.
    expect(screen.getByText("Out of scope")).toBeTruthy();
    expect(screen.getByText("out")).toBeTruthy();
    expect(screen.getByText("manager@one.example.test")).toBeTruthy();
    fireEvent.click(await screen.findByRole("radio", { name: "Reject" }));
    expect(screen.getByLabelText<HTMLTextAreaElement>("Comment").required).toBe(true);
    fill("Comment", "It can reach the payment API");
    await accessible();
    calls.routes["GET /reviews/v-1"] = review(
      { decision: "reject", comment: "It can reach the payment API", decidedBy: "me@one.example.test", decidedAt: "2026-12-28T10:00:00Z" },
      { status: "decided" },
    );
    click("Confirm with your passkey");
    expect(await screen.findByText("Your decision was saved.")).toBeTruthy();
    expect(await screen.findByRole("heading", { name: "Rejected" })).toBeTruthy();
    const sent = await signedWhatWasSent(calls, DECIDE, {
      action: "decideReview",
      resourceType: "review_task",
      resourceId: "v-1",
    });
    expect(sent?.body).toEqual({ decision: "reject", rationale: "It can reach the payment API" });
    expect(sent?.headers.get("If-Match")).toBe(TASK.etag);
    expect(screen.queryByRole("button", { name: "Confirm with your passkey" })).toBeNull();
  });

  it("send nothing when the passkey dialog is closed", async () => {
    passkeys(null);
    const calls = core("internal_assessor", { ...challenge, "GET /reviews/v-1": review() });
    open("/reviews/v-1");
    fireEvent.click(await screen.findByRole("radio", { name: "Approve" }));
    click("Confirm with your passkey");
    expect((await screen.findByRole("alert")).textContent).toContain("Nothing was sent");
    expect(calls.posts(DECIDE)).toHaveLength(0);
  });

  it("say what the AI wrote, and offer no decision on what cannot be shown", async () => {
    core("internal_assessor", {
      "GET /reviews/v-1": review(
        {
          title: "Encrypt demo data",
          details: [
            { name: "requirement", value: "SDS-1.1" },
            { name: "cause", value: "request_human_review" },
            { name: "source", value: "ai" },
            { name: "reason", value: "Two documents disagree" },
          ],
        },
        { kind: "ai_review_request" },
      ),
    });
    open("/reviews/v-1");
    expect(await screen.findByText("The AI")).toBeTruthy();
    expect(screen.getByText("AI run started by")).toBeTruthy();
    expect(screen.queryByText("Asked by")).toBeNull();
    cleanup();
    core("internal_assessor", { "GET /reviews/v-1": review({ title: null, details: [] }) });
    open("/reviews/v-1");
    expect(await screen.findByText(/cannot be decided here/)).toBeTruthy();
    expect(screen.queryByRole("radio")).toBeNull();
  });

  it("always name the component, even one called like the assessment", async () => {
    core("internal_assessor", { "GET /reviews/v-1": review({ title: "Yearly check" }) });
    open("/reviews/v-1");
    expect(await screen.findByText("About")).toBeTruthy();
    expect(screen.getAllByText("Yearly check")).toHaveLength(2);
  });

  it("can be taken, so that colleagues see it", async () => {
    const calls = core("internal_assessor", {
      "GET /reviews/v-1": review(),
      "POST /reviews/v-1/assignment": { json: TASK },
    });
    open("/reviews/v-1");
    fireEvent.click(await screen.findByRole("button", { name: "Take this review" }));
    expect(await screen.findByText(/yours now/)).toBeTruthy();
    expect(calls.posts("/reviews/v-1/assignment")[0]?.body).toEqual({ assigneeUserId: "u-9" });
  });

  it.each([
    ["who asked", { refusal: "SOD_VIOLATION", requestedByMe: true }, {}, /Somebody else has to decide/],
    ["another role", { refusal: "NOT_ELIGIBLE" }, {}, /does not decide this kind/],
    ["a taken review", {}, { status: "assigned" }, /colleague has taken/],
    ["a closed review", {}, { status: "cancelled" }, /closed without a decision/],
    ["changes", { comment: "Name the owner", refusal: "SOD_VIOLATION" }, {}, /Name the owner/],
    [
      "earlier changes",
      {
        comment: "And the network",
        refusal: "SOD_VIOLATION",
        requestedChanges: [
          { text: "Name the owner", writtenBy: "a@one.example.test", writtenAt: "2026-12-28T10:00:00Z" },
          { text: "And the network", writtenBy: null, writtenAt: "2026-12-28T11:00:00Z" },
        ],
      },
      {},
      /Name the owner/,
    ],
  ])("offer no decision or explain: %s", async (_, changes, task, text) => {
    core("compliance_manager", { "GET /reviews/v-1": review(changes, task) });
    open("/reviews/v-1");
    expect(await screen.findByText(text)).toBeTruthy();
    await accessible();
    // Last, because a form would only appear once the passkeys are loaded.
    expect(screen.queryByRole("radio")).toBeNull();
  });

  it("lead to the passkeys when there is none", async () => {
    core("internal_assessor", { "GET /reviews/v-1": review(), "GET /me/webauthn/credentials": { json: [] } });
    open("/reviews/v-1");
    expect((await screen.findByRole("link", { name: "Add a passkey" })).getAttribute("href")).toBe("/passkeys");
    expect(screen.queryByRole("button", { name: "Confirm with your passkey" })).toBeNull();
  });

  it("that do not exist have a heading and an explanation", async () => {
    core("internal_assessor");
    open("/reviews/v-9");
    expect((await screen.findByRole("alert")).textContent).toContain("does not exist");
    expect(screen.getByRole("heading", { level: 1 }).textContent).toBe("Review");
  });
});

describe("my passkeys", () => {
  const MINE = "/me/webauthn/credentials";
  const OPTIONS = {
    "POST /me/webauthn/registration-options": { status: 201, json: { registrationId: "g-1", publicKey: { challenge: "c" } } },
  };
  const NAME = "Name, for example “Work laptop”";

  it("the first is added without a confirmation", async () => {
    passkeys();
    const calls = core("compliance_manager", { ...OPTIONS, [`GET ${MINE}`]: { json: [] }, [`POST ${MINE}`]: { status: 201, json: PASSKEY } });
    open("/passkeys");
    expect(await screen.findByText(/no passkey yet/)).toBeTruthy();
    fill(NAME, "Work laptop");
    await accessible();
    click("Add a passkey");
    expect(await screen.findByText("The passkey was added.")).toBeTruthy();
    const [sent] = calls.posts(MINE);
    expect(sent?.body).toEqual({ registrationId: "g-1", label: "Work laptop", credential: ASSERTION });
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBeNull();
  });

  it("a further one is confirmed with one that exists", async () => {
    passkeys();
    const calls = core("compliance_manager", { ...OPTIONS, ...challenge, [`POST ${MINE}`]: { status: 201, json: PASSKEY } });
    open("/passkeys");
    await screen.findByRole("rowheader", { name: "Work laptop" });
    expect(screen.queryByRole("button", { name: /Remove/ })).toBeNull(); // never the last one
    fill(NAME, "Key");
    click("Add a passkey");
    expect(await screen.findByText("The passkey was added.")).toBeTruthy();
    const [sent] = calls.posts(MINE);
    const subject = { action: "registerWebAuthnCredential", resourceType: "webauthn_credential", resourceId: "g-1" };
    expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({ ...subject, resourceDigest: await digest(subject, sent?.body) });
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
  });

  it("after five minutes a new sign-in is offered", async () => {
    passkeys();
    core("compliance_manager", {
      [`GET ${MINE}`]: { json: [] },
      "POST /me/webauthn/registration-options": { status: 403, json: { title: "Forbidden", code: "ENROLMENT_NOT_ALLOWED" } },
    });
    open("/passkeys");
    await screen.findByText(/no passkey yet/);
    fill(NAME, "Key");
    click("Add a passkey");
    expect((await screen.findByRole("link", { name: "Sign in again" })).getAttribute("href")).toBe("/api/v1/auth/login?reauth=true");
    expect(screen.getByRole("alert").textContent).toContain("shortly after signing in");
  });

  it("one of two is removed with a confirmation", async () => {
    passkeys();
    const calls = core("compliance_manager", {
      ...challenge,
      [`GET ${MINE}`]: { json: [PASSKEY, { ...PASSKEY, credentialId: "k-2", label: "Old key" }] },
      [`DELETE ${MINE}/k-2`]: { status: 204 },
    });
    open("/passkeys");
    fireEvent.click(await screen.findByRole("button", { name: "Remove Old key" }));
    expect(await screen.findByText("The passkey was removed.")).toBeTruthy();
    const sent = calls.calls.find((c) => c.method === "DELETE");
    expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
  });

  it("an old browser is told so", async () => {
    core("compliance_manager");
    open("/passkeys");
    await screen.findByRole("rowheader", { name: "Work laptop" });
    fill(NAME, "Key");
    click("Add a passkey");
    expect((await screen.findByRole("alert")).textContent).toContain("cannot use passkeys");
  });
});
