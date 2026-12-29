import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { ASSESSMENT, ORG } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const PAGE = `/organizations/${ORG}/assessments/a-1/facts`;
const FACTS = "/assessments/a-1/facts";
const CHAT = "/assessments/a-1/chat/messages";
const RUNS = "/assessments/a-1/agent-runs";
const HOSTILE = '<img src=x onerror="alert(1)"> [click](https://example.test)';
const QUESTION = "Does this environment store demo data?";
const ABOUT = "Does this component store demo data?";

const candidate = (changes: object = {}) => ({
  value: true,
  label: "ai_inference",
  recordedBy: null,
  recordedByMe: false,
  messageId: "m-1",
  evidenceId: null,
  page: null,
  quote: HOSTILE,
  recordedAt: "2026-12-29T10:00:00Z",
  ...changes,
});
const fact = (changes: object = {}) => ({
  fact: "environment.stores_demo_data",
  type: "boolean",
  question: QUESTION,
  state: "missing",
  value: null,
  candidates: [],
  ...changes,
});
const known = (environment: object[], components: object[] = []) => ({
  [`GET ${FACTS}`]: {
    json: {
      componentsQuestion: "Which systems belong to it?",
      componentQuestions: [{ fact: "component.stores_demo_data", type: "boolean", text: ABOUT }],
      environment,
      components,
    },
  },
  [`POST ${FACTS}`]: { status: 201, json: { factId: "f-1", fact: "x", component: null, state: "confirmed" } },
});
const message = (changes: object = {}) => ({
  messageId: "m-1",
  role: "person",
  text: "We store demo data.",
  fact: null,
  component: null,
  writtenBy: "p-1",
  writtenByMe: true,
  createdAt: "2026-12-29T10:00:00Z",
  ...changes,
});
const ai = (...messages: object[]) => ({
  "GET /ai-status": { json: { mode: "simulated" } },
  [`GET ${RUNS}`]: { json: { items: [] } },
  [`GET ${CHAT}`]: { json: { messages, more: false } },
  [`POST ${CHAT}`]: { status: 201, json: { messageId: "m-2", dlpOutcome: "clean" } },
  [`POST ${RUNS}`]: { status: 201, json: {} },
});
const state = (lifecycleState: string, changes: object = {}) => ({
  "GET /assessments/a-1": { json: { ...ASSESSMENT, lifecycleState, ...changes } },
});

beforeEach(() => {
  forgetSession();
  window.sessionStorage.clear();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("facts", () => {
  it("shows what the AI read with its source, and confirms it on a person's word only", async () => {
    const calls = core("compliance_manager", known([fact({ state: "to_confirm", candidates: [candidate()] })]));
    open(PAGE);
    expect(await screen.findByText("The AI read this. Please check it")).toBeTruthy();
    expect(screen.getByText(HOSTILE).tagName).toBe("BLOCKQUOTE");
    expect(document.querySelector("img, blockquote a")).toBeNull();
    expect(calls.posts(FACTS)).toHaveLength(0);
    await accessible();
    click(`Yes: ${QUESTION}`);
    await waitFor(() => {
      expect(calls.posts(FACTS)[0]?.body).toEqual({ fact: "environment.stores_demo_data", value: true });
    });
    expect(calls.posts(FACTS)[0]?.headers.get("Idempotency-Key")).toBeTruthy();
  });

  it("shows both sides of a contradiction and chooses none", async () => {
    core(
      "internal_assessor",
      known([
        fact({
          state: "contradiction",
          candidates: [
            candidate({ value: false, label: "customer_declaration", messageId: null, quote: null, recordedByMe: true }),
            candidate({ messageId: null, evidenceId: "ev-1", page: 2, quote: "Stores demo data" }),
          ],
        }),
      ]),
    );
    open(PAGE);
    expect(await screen.findByText(/contradict each other/)).toBeTruthy();
    expect(screen.getByText(/You said/).textContent).toContain("No");
    expect(screen.getByText(/The AI read/).textContent).toContain("Yes");
    expect(screen.getByRole("link", { name: "this evidence" }).getAttribute("href")).toContain("/a-1/evidence/ev-1");
    expect(screen.queryByText(/Confirmed/)).toBeNull();
  });

  it("changes a confirmed answer, also to not known", async () => {
    const calls = core("product_owner", known([fact({ state: "confirmed", value: false })]));
    open(PAGE);
    expect(await screen.findByText("Confirmed: No")).toBeTruthy();
    expect(screen.queryByRole("button", { name: `Yes: ${QUESTION}` })).toBeNull();
    click(`Change the answer: ${QUESTION}`);
    click(`I do not know: ${QUESTION}`);
    await waitFor(() => {
      expect(calls.posts(FACTS)[0]?.body).toEqual({ fact: "environment.stores_demo_data", value: null });
    });
  });

  it("takes a number", async () => {
    const calls = core("product_owner", known([fact({ fact: "environment.sites", type: "integer", question: "How many sites?" })]));
    open(PAGE);
    await screen.findByText("How many sites?");
    fill("Answer: How many sites?", "3");
    click("Save");
    await waitFor(() => {
      expect(calls.posts(FACTS)[0]?.body).toEqual({ fact: "environment.sites", value: 3 });
    });
  });

  it("adds a component and answers for one", async () => {
    const calls = core(
      "security_manager",
      known([], [
        { component: "Card vault", scopeResult: "undetermined", facts: [fact({ fact: "component.stores_demo_data", question: ABOUT })] },
      ]),
    );
    open(PAGE);
    const vault = await screen.findByRole("region", { name: "Card vault" });
    expect(within(vault).getByText(/scope is open/)).toBeTruthy();
    click(`No: ${ABOUT} (Card vault)`);
    await waitFor(() => {
      expect(calls.posts(FACTS)[0]?.body).toEqual({ fact: "component.stores_demo_data", component: "Card vault", value: false });
    });
    fill("Name of the component", " Print server ");
    fill(ABOUT, "unknown");
    click("Add");
    await waitFor(() => {
      expect(calls.posts(FACTS)[1]?.body).toEqual({ fact: "component.stores_demo_data", component: "Print server", value: null });
    });
  });

  it.each([
    ["external_assessor", {}],
    ["compliance_manager", state("approved_readiness", { immutable: true })],
  ])("only shows them to %s when nothing may be changed", async (role, routes) => {
    core(role, { ...known([fact()]), ...ai(message()), ...routes });
    open(PAGE);
    expect(await screen.findByText("Nobody has answered this yet")).toBeTruthy();
    expect(await screen.findByText("We store demo data.")).toBeTruthy();
    for (const name of [/^Yes/, /^Add/, "Send", /^Let the AI/]) expect(screen.queryByRole("button", { name })).toBeNull();
  });

  it("is not offered to people who may not read it", async () => {
    core("evidence_contributor");
    open(`/organizations/${ORG}/assessments/a-1`);
    await screen.findByRole("heading", { level: 1, name: "Yearly check" });
    expect(screen.queryByRole("link", { name: "Facts" })).toBeNull();
  });

  it("works without AI", async () => {
    const calls = core("compliance_manager", known([fact()]));
    open(PAGE);
    expect(await screen.findByRole("button", { name: `Yes: ${QUESTION}` })).toBeTruthy();
    expect(screen.queryByRole("heading", { name: "Chat" })).toBeNull();
    expect(calls.calls.some((c) => c.path === CHAT)).toBe(false);
  });
});

describe("chat", () => {
  it("shows messages as plain text, sends one and lets the AI read it", async () => {
    const calls = core("compliance_manager", {
      ...known([fact()]),
      ...ai(message(), message({ messageId: "m-9", role: "assistant", text: HOSTILE, writtenBy: null, writtenByMe: false })),
    });
    open(PAGE);
    const list = await screen.findByRole("list", { name: "Messages" });
    expect(within(list).getByText(HOSTILE)).toBeTruthy();
    expect(list.querySelector("img, a")).toBeNull();
    await accessible();
    fill("Your message", "The vault stores demo data.");
    click("Send");
    await waitFor(() => {
      expect(calls.posts(RUNS)[0]?.body).toEqual({ graph: "discovery" });
    });
    expect(calls.posts(CHAT)[0]?.body).toEqual({ text: "The vault stores demo data." });
    expect(screen.getByLabelText<HTMLTextAreaElement>("Your message").value).toBe("");
  });

  it("says when something was replaced before saving", async () => {
    core("compliance_manager", {
      ...known([fact()]),
      ...ai(),
      [`POST ${CHAT}`]: { status: 201, json: { messageId: "m-2", dlpOutcome: "redacted" } },
    });
    open(PAGE);
    await screen.findByText("Nobody has written anything yet.");
    fill("Your message", "Something");
    click("Send");
    expect(await screen.findByText(/It was replaced before the message was saved/)).toBeTruthy();
  });

  it("keeps the text when it could not be saved, and starts nothing", async () => {
    const calls = core("compliance_manager", { ...known([fact()]), ...ai(), [`POST ${CHAT}`]: "unreachable" });
    open(PAGE);
    await screen.findByText("Nobody has written anything yet.");
    fill("Your message", "Something");
    click("Send");
    await screen.findByRole("alert");
    expect(screen.getByLabelText<HTMLTextAreaElement>("Your message").value).toBe("Something");
    expect(calls.posts(RUNS)).toHaveLength(0);
  });

  it("says that a message is saved while the AI is still busy", async () => {
    core("compliance_manager", {
      ...known([fact()]),
      ...ai(),
      [`POST ${RUNS}`]: { status: 409, json: { status: 409, code: "RUN_ALREADY_ACTIVE", title: "busy" } },
    });
    open(PAGE);
    await screen.findByText("Nobody has written anything yet.");
    fill("Your message", "Something");
    click("Send");
    expect(await screen.findByText(/Your message is saved. The AI is still busy/)).toBeTruthy();
  });
});

describe("proposals", () => {
  it("are asked for while scope and applicability are decided", async () => {
    const calls = core("compliance_manager", { ...known([fact()]), ...ai(), ...state("scoping") });
    open(PAGE);
    const start = "Let the AI propose scope and applicability";
    await screen.findByRole("button", { name: start });
    click(start);
    await waitFor(() => {
      expect(calls.posts(RUNS)[0]?.body).toEqual({ graph: "scoping_applicability" });
    });
  });

  it("are not offered in other states", async () => {
    core("compliance_manager", { ...known([fact()]), ...ai(), ...state("discovery") });
    open(PAGE);
    expect(await screen.findByText(/The AI can propose these while/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: /propose scope/ })).toBeNull();
  });
});
