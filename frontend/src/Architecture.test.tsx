import { cleanup, fireEvent, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { graph, inWords, layout, mermaid, VIEWS, type View } from "./architecture/drawing";
import { ELEMENT_TYPES, nextId, RELATIONSHIP_TYPES, without, type Model } from "./architecture/model";
import { ORG } from "./test/core";
import { accessible, click, core, fill, open } from "./test/page";

const SHOP: Model = {
  elements: [
    { elementId: "c-1", type: "mobile_application", name: "app", componentVersion: "2.1" },
    { elementId: "c-2", type: "api", name: "gateway" },
    { elementId: "c-3", type: "database", name: "orders" },
    { elementId: "c-4", type: "deployment_environment", name: "cluster" },
    { elementId: "c-5", type: "service", name: "wiki" },
  ],
  relationships: [
    { relationshipId: "r-1", from: "c-1", to: "c-2", type: "communicates_with" },
    { relationshipId: "r-2", from: "c-3", to: "c-4", type: "hosted_on" },
  ],
  dataFlows: [
    { flowId: "f-1", kind: "payment", dataTypes: ["pan", "token"], path: ["c-1", "c-2", "c-3"] },
    { flowId: "f-2", kind: "sensitive", dataTypes: ["personal_data"], path: ["c-3", "c-2"] },
  ],
  trustBoundaries: [
    { boundaryId: "b-1", name: "inside", members: ["c-2", "c-3"] },
    { boundaryId: "b-2", name: "data", members: ["c-3"] },
  ],
};
const names = (view: View) => graph(SHOP, view).nodes.map((n) => n.name);

describe("the diagrams", () => {
  it("shows in each view what belongs to it, and nothing that is not recorded", () => {
    expect(names("system")).toEqual(["app", "gateway", "orders", "cluster", "wiki"]);
    expect(names("deployment")).toEqual(["orders", "cluster"]);
    expect(names("network")).toEqual(["app", "gateway", "orders"]);
    expect(names("payment")).toEqual(["app", "gateway", "orders"]);
    expect(names("sensitive")).toEqual(["gateway", "orders"]);
    expect(graph(SHOP, "payment").edges.map((e) => `${e.from} ${e.to}`)).toEqual(["c-1 c-2", "c-2 c-3"]);
    expect(inWords(SHOP, "sensitive")).toEqual(["orders → gateway: Personal data"]);
  });

  it("draws a component once and names the other boundaries it is in", () => {
    const g = graph(SHOP, "boundaries");
    expect(g.groups.map((x) => x.members)).toEqual([["c-2", "c-3"], []]);
    expect(g.nodes.find((n) => n.id === "c-3")?.also).toEqual(["data"]);
    expect(layout(g).nodes).toHaveLength(5);
  });

  it("places every component of every view without one lying on another", () => {
    const circle: Model = {
      ...SHOP,
      relationships: ELEMENT_TYPES.map((_, i) => ({
        relationshipId: `r-${String(i + 1)}`,
        from: `c-${String(i + 1)}`,
        to: `c-${String(((i + 1) % ELEMENT_TYPES.length) + 1)}`,
        type: RELATIONSHIP_TYPES[i % RELATIONSHIP_TYPES.length] ?? "depends_on",
      })),
      elements: ELEMENT_TYPES.map((type, i) => ({ elementId: `c-${String(i + 1)}`, type, name: `part ${String(i)}` })),
      dataFlows: [],
      trustBoundaries: [],
    };
    for (const model of [SHOP, circle]) {
      for (const view of Object.keys(VIEWS) as View[]) {
        const g = graph(model, view);
        const picture = layout(g);
        expect(picture.nodes).toHaveLength(g.nodes.length);
        expect(picture.lines).toHaveLength(g.edges.length);
        expect(new Set(picture.nodes.map((n) => `${String(n.x)} ${String(n.y)}`)).size).toBe(g.nodes.length);
        for (const n of picture.nodes) {
          expect(n.x + 190).toBeLessThanOrEqual(picture.width);
          expect(n.y + 58).toBeLessThanOrEqual(picture.height);
        }
      }
    }
  });

  it("draws 500 components quickly", () => {
    const many: Model = {
      elements: Array.from({ length: 500 }, (_, i) => ({ elementId: `c-${String(i)}`, type: "service", name: `s ${String(i)}` })),
      relationships: Array.from({ length: 2000 }, (_, i) => ({
        relationshipId: `r-${String(i)}`, from: `c-${String(i % 500)}`, to: `c-${String((i * 7 + 1) % 500)}`, type: "depends_on",
      })),
      dataFlows: [],
      trustBoundaries: [],
    };
    const start = performance.now();
    expect(layout(graph(many, "system")).nodes).toHaveLength(500);
    expect(performance.now() - start).toBeLessThan(2000);
  });

  it("writes Mermaid in which a name is never code", () => {
    expect(mermaid(SHOP, "payment")).toBe(
      [
        "flowchart LR",
        '  n1["app (Mobile application 2.1)"]',
        '  n2["gateway (API)"]',
        '  n3["orders (Database)"]',
        '  n1 -->|"Card number, Token"| n2',
        '  n2 -->|"Card number, Token"| n3',
        "",
      ].join("\n"),
    );
    const evil = { ...SHOP, elements: SHOP.elements.map((e) => ({ ...e, name: 'x"]\n click n1 "https://evil.example" <img>' })) };
    const text = mermaid(evil, "payment");
    expect(text.split("\n")).toHaveLength(7);
    // Whatever it holds stays between the two quotation marks of its box.
    expect(text).not.toMatch(/[<\]]\s*click|</);
    for (const line of text.split("\n").slice(1, -1)) expect(line.match(/"/g)).toHaveLength(2);
  });
});

describe("the model", () => {
  it("never gives a used number again while it is known, and takes connections along", () => {
    expect(nextId("c", ["c-1", "c-9", "r-20"])).toBe("c-10");
    expect(nextId("c", [])).toBe("c-1");
    const left = without(SHOP, "c-4");
    expect(left.relationships.map((r) => r.relationshipId)).toEqual(["r-1"]);
    expect(without(SHOP, "c-3").trustBoundaries.map((b) => b.members)).toEqual([["c-2"], []]);
  });
});

describe("the architecture screen", () => {
  const VERSIONS = "/environments/e-1/architecture-versions";
  const AT = `/organizations/${ORG}/environments/e-1/architecture`;
  const facts = [{ key: "a", value: 1, label: "customer_declaration", sources: [{ kind: "customer_confirmation", ref: "p" }] }];
  const version = (no: number, decision: object | null) => ({
    architectureVersionId: `av-${String(no)}`, versionNo: no, createdAt: "2027-01-01T00:00:00Z", confirmed: decision !== null, proposedByAi: false, decision, etag: `"av-${String(no)}-open"`,
  });
  const CONFIRMED = { decision: "confirm", corrections: null, decidedAt: "2027-01-01T00:00:00Z" };
  const stored = {
    json: {
      schemaVersion: "1.0", architectureVersionId: "av-2", environmentId: "e-1", versionNo: 2, createdAt: "2027-01-01T00:00:00Z",
      elements: SHOP.elements.map((e) => ({ ...e, facts })),
      relationships: SHOP.relationships.map((r) => ({ ...r, facts })),
      dataFlows: SHOP.dataFlows.map((f) => ({ ...f, facts })),
      trustBoundaries: SHOP.trustBoundaries.map((b) => ({ ...b, facts })),
    },
  };
  const two = (decision: object | null = null) => ({
    [`GET ${VERSIONS}`]: { json: [version(2, decision), version(1, CONFIRMED)] },
    "GET /architecture-versions/av-2": stored,
    "GET /architecture-versions/av-1": stored,
  });
  const saved: { name: string; text: Promise<string> }[] = [];
  beforeEach(() => {
    saved.length = 0;
    let content: Blob | undefined;
    vi.stubGlobal("URL", Object.assign(URL, {
      createObjectURL: (b: Blob) => { content = b; return "blob:x"; },
      revokeObjectURL: () => undefined,
    }));
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
      if (content) saved.push({ name: this.download, text: content.text() });
    });
  });
  afterEach(() => { vi.restoreAllMocks(); });

  it("records the first version from nothing", async () => {
    const calls = core("security_manager", { [`GET ${VERSIONS}`]: { json: [] }, [`POST ${VERSIONS}`]: { status: 201, json: { architectureVersionId: "av-1" } } });
    open(AT);
    for (const [name, kind] of [["shop", "application"], ["orders", "database"]] as const) {
      fireEvent.click(await screen.findByRole("button", { name: "Add a component" }));
      fill("Name", name);
      fill("Kind of component", kind);
      click("Take over");
    }
    click("Add a data flow");
    fill("Kind of flow", "sensitive");
    fireEvent.click(screen.getByLabelText("Personal data"));
    fill("Starts at", "c-1");
    fill("Then to (1)", "c-2");
    await accessible();
    click("Take over");
    await accessible();
    click("Save as a new version");
    await screen.findByText(/Saved as a new version/);
    expect(calls.posts(VERSIONS)[0]?.body).toEqual({
      basedOn: null,
      elements: [
        { elementId: "c-1", type: "application", name: "shop" },
        { elementId: "c-2", type: "database", name: "orders" },
      ],
      relationships: [],
      dataFlows: [{ flowId: "f-1", kind: "sensitive", dataTypes: ["personal_data"], path: ["c-1", "c-2"] }],
      trustBoundaries: [],
    });
  });

  it("changes a component chosen in the diagram and sends no sources", async () => {
    const calls = core("compliance_manager", { ...two(CONFIRMED), [`POST ${VERSIONS}`]: { status: 201, json: {} } });
    open(AT);
    const picture = await screen.findByRole("img");
    fireEvent.click(within(picture).getByText("gateway"));
    fill("Name", "ORDERS ");
    expect(screen.getByRole("alert").textContent).toContain("has this name");
    fill("Name", "edge");
    click("Take over");
    click("Save as a new version");
    await screen.findByText(/Saved as a new version/);
    const body = calls.posts(VERSIONS)[0]?.body as { basedOn: string; elements: object[] };
    expect(body.basedOn).toBe("av-2");
    expect(body.elements[1]).toEqual({ elementId: "c-2", type: "api", name: "edge" });
    expect(JSON.stringify(body)).not.toContain("facts");
  });

  it("does not take out a component that a data flow needs", async () => {
    core("compliance_manager", two(CONFIRMED));
    open(AT);
    fireEvent.click(await screen.findByRole("button", { name: "Remove orders" }));
    expect(screen.getByText(/part of 2 data flow/)).toBeTruthy();
    click("Remove cluster");
    expect(screen.getByText(/Removed “cluster” and 1 connection/)).toBeTruthy();
    click("Undo my changes");
    expect(screen.getByRole("button", { name: "Remove cluster" })).toBeTruthy();
  });

  it("takes no decision while the screen shows something that is not stored", async () => {
    core("compliance_manager", two());
    open(AT);
    await screen.findByRole("button", { name: "Confirm this version" });
    click("Remove cluster");
    expect(screen.queryByRole("button", { name: "Confirm this version" })).toBeNull();
    expect(screen.getByText(/Save or undo your changes before/)).toBeTruthy();
    click("Undo my changes");
    expect(screen.getByRole("button", { name: "Confirm this version" })).toBeTruthy();
    click("Add a component");
    expect(screen.queryByRole("button", { name: "Confirm this version" })).toBeNull();
  });

  it("gives a new component no id that one taken out had", async () => {
    const calls = core("compliance_manager", { ...two(CONFIRMED), [`POST ${VERSIONS}`]: { status: 201, json: { architectureVersionId: "av-3" } } });
    open(AT);
    await screen.findByRole("button", { name: "Remove wiki" });
    click("Remove wiki");
    click("Add a component");
    fill("Name", "mailer");
    fill("Kind of component", "service");
    click("Take over");
    click("Save as a new version");
    await screen.findByText(/Saved as a new version/);
    const body = calls.posts(VERSIONS)[0]?.body as { elements: { elementId: string; name: string }[] };
    const last = SHOP.elements.map((e) => Number(e.elementId.slice(2))).reduce((a, b) => Math.max(a, b));
    expect(body.elements.find((e) => e.name === "mailer")?.elementId).toBe(`c-${String(last + 1)}`);
  });

  it("lets the newest version be confirmed or rejected with a reason", async () => {
    const calls = core("product_owner", { ...two(), "POST /architecture-versions/av-2/confirmation": { json: {} } });
    open(AT);
    await screen.findByRole("heading", { name: "Version 2: Not confirmed yet" });
    await screen.findByRole("button", { name: "Something is wrong" });
    click("Something is wrong");
    fill("What is wrong", "The mail server is missing");
    await accessible();
    click("Reject this version");
    await screen.findByText(/Save a corrected version/);
    expect(calls.posts("/architecture-versions/av-2/confirmation")[0]?.body).toEqual({
      decision: "reject", corrections: "The mail server is missing",
    });
    expect(calls.posts("/architecture-versions/av-2/confirmation")[0]?.headers.get("If-Match")).toBe('"av-2-open"');
    cleanup();
    core("security_manager", two());
    open(AT);
    await screen.findByText(/A compliance manager or product owner confirms/);
    expect(screen.queryByRole("button", { name: "Confirm this version" })).toBeNull();
  });

  const REJECTED = { ...CONFIRMED, decision: "reject", corrections: "No such thing" };
  const READ = [
    {
      key: "recorded", value: true, label: "ai_inference",
      sources: [{ kind: "ai_inference_run", ref: "run-1" }, { kind: "evidence_record", ref: "ev-1" }],
    },
  ];
  const byAi = (decision: object | null, ...earlier: object[]) => ({
    [`GET ${VERSIONS}`]: { json: [{ ...version(2, decision), proposedByAi: true, proposal: { agentRunId: "run-1", assessmentId: "a-1" } }, ...earlier] },
    "GET /architecture-versions/av-2": {
      json: {
        ...stored.json,
        elements: stored.json.elements.map((e) =>
          e.name === "wiki" ? { ...e, facts: READ } : e),
      },
    },
    "GET /architecture-versions/av-1": stored,
  });

  it("says what the AI read and that it does not count yet", async () => {
    core("product_owner", byAi(null, version(1, CONFIRMED)));
    open(AT);
    await screen.findByText(/It counts for nothing until you confirm it/);
    const read = (await screen.findByText("Read by the AI (1)")).closest("details") as HTMLElement;
    expect(within(read).getAllByRole("listitem").map((li) => li.textContent)).toEqual(["wiki (Service) read in this evidence"]);
    expect(within(read).getByRole("link").getAttribute("href")).toMatch(/\/assessments\/a-1\/evidence\/ev-1$/);
    await accessible();
  });

  it("compares with the version people stand behind, not with a rejected proposal", async () => {
    core("product_owner", {
      ...byAi(REJECTED, version(1, CONFIRMED)),
      [`GET ${VERSIONS}`]: {
        json: [version(3, null), { ...version(2, REJECTED), proposedByAi: true }, version(1, CONFIRMED)],
      },
      "GET /architecture-versions/av-3": stored,
    });
    open(AT);
    await screen.findByText("What changed since version 1");
  });

  it("goes on from the version before after a rejected proposal of the AI", async () => {
    const calls = core("product_owner", byAi(REJECTED, version(1, CONFIRMED)));
    open(AT);
    await screen.findByText(/Below is version 1, as it was before/);
    await screen.findByRole("img");
    expect(screen.queryByText(/Read by the AI/)).toBeNull();
    expect(calls.calls.some((c) => c.path === "/architecture-versions/av-2")).toBe(false);
    cleanup();
    core("product_owner", byAi(REJECTED));
    open(AT);
    await screen.findByText(/Describe your systems yourself/);
  });

  it("shows an earlier version without letting anybody change it, and what came after", async () => {
    core("compliance_manager", {
      ...two(CONFIRMED),
      "GET /architecture-versions/av-2/diff?against=av-1": {
        json: {
          changes: [{ part: "element", id: "c-5", change: "added", before: null, after: { name: "wiki", type: "service" } }],
          affectedComponents: ["wiki"],
        },
      },
    });
    open(AT);
    const details = (await screen.findByText("What changed since version 1")).closest("details") as HTMLDetailsElement;
    details.open = true;
    fireEvent(details, new Event("toggle"));
    expect(await screen.findByText("Component wiki: Added")).toBeTruthy();
    fill("Version", "av-1");
    await screen.findByText(/This is an earlier version/);
    await screen.findByRole("img");
    expect(screen.queryByRole("button", { name: /Add|Remove|Save as a new/ })).toBeNull();
  });

  it("saves what is shown as SVG and as Mermaid", async () => {
    core("external_assessor", two(CONFIRMED));
    open(AT);
    await screen.findByRole("img");
    click("Payment data flows");
    click("Save as SVG");
    click("Save as Mermaid");
    expect(saved.map((s) => s.name)).toEqual(["architecture-v2-payment.svg", "architecture-v2-payment.mmd"]);
    const svg = new DOMParser().parseFromString((await saved[0]?.text) ?? "", "image/svg+xml");
    expect(svg.querySelector("parsererror")).toBeNull();
    expect(svg.documentElement.namespaceURI).toBe("http://www.w3.org/2000/svg");
    expect(svg.documentElement.textContent).toContain("orders");
    expect(await saved[1]?.text).toContain("flowchart LR");
  });
});
