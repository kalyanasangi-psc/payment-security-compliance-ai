import { label } from "../ui/labels";
import { CONNECTIONS, nameOf, type Model } from "./model";

/** The six diagrams of the requirements (FR-ARCH-03), all drawn from the one model. */
export const VIEWS = {
  system: "System",
  deployment: "Deployment",
  network: "Network",
  payment: "Payment data flows",
  sensitive: "Sensitive data flows",
  boundaries: "Trust boundaries",
} as const;
export type View = keyof typeof VIEWS;

export interface Node {
  id: string;
  name: string;
  /** The kind of component, and its version if there is one. */
  kind: string;
  /** Other boundaries it also belongs to; it is drawn once. */
  also: string[];
}
export interface Edge {
  from: string;
  to: string;
  text: string;
}
export interface Group {
  id: string;
  name: string;
  members: string[];
}
export interface Graph {
  nodes: Node[];
  edges: Edge[];
  groups: Group[];
}

/** What a view shows: a part of the model, never more than is recorded. */
export function graph(model: Model, view: View): Graph {
  const links = (types?: string[]): Edge[] =>
    model.relationships
      .filter((r) => !types || types.includes(r.type))
      .map((r) => ({ from: r.from, to: r.to, text: CONNECTIONS[r.type] }));
  const flows = (kind?: string): Edge[] =>
    model.dataFlows
      .filter((f) => !kind || f.kind === kind)
      .flatMap((f) =>
        f.path.slice(1).map((to, i) => ({ from: f.path[i] ?? to, to, text: f.dataTypes.map(label).join(", ") })),
      );
  const ofTypes = (...types: string[]) => model.elements.filter((e) => types.includes(e.type)).map((e) => e.elementId);
  let edges: Edge[];
  let alone: string[];
  switch (view) {
    case "system":
      edges = links();
      alone = model.elements.map((e) => e.elementId);
      break;
    case "deployment":
      edges = links(["hosted_on", "managed_by"]);
      alone = ofTypes("deployment_environment", "cloud_resource");
      break;
    case "network":
      edges = [...links(["communicates_with"]), ...flows()];
      alone = ofTypes("network_component", "external_system");
      break;
    case "payment":
    case "sensitive":
      edges = flows(view);
      alone = [];
      break;
    case "boundaries":
      edges = [...links(["communicates_with"]), ...flows()];
      alone = model.elements.map((e) => e.elementId);
  }
  const shown = new Set([...alone, ...edges.flatMap((e) => [e.from, e.to])]);
  const taken = new Set<string>();
  const groups =
    view === "boundaries"
      ? model.trustBoundaries.map((b) => {
          const members = b.members.filter((m) => shown.has(m) && !taken.has(m));
          members.forEach((m) => taken.add(m));
          return { id: b.boundaryId, name: b.name, members };
        })
      : [];
  const drawnIn = new Map(groups.flatMap((g) => g.members.map((m) => [m, g.id] as const)));
  return {
    nodes: model.elements
      .filter((e) => shown.has(e.elementId))
      .map((e) => ({
        id: e.elementId,
        name: e.name,
        kind: label(e.type) + (e.componentVersion ? ` ${e.componentVersion}` : ""),
        also:
          view === "boundaries"
            ? model.trustBoundaries
                .filter((b) => b.members.includes(e.elementId) && b.boundaryId !== drawnIn.get(e.elementId))
                .map((b) => b.name)
            : [],
      })),
    edges: merged(edges),
    groups,
  };
}

/** One arrow per pair and direction, with everything it stands for. */
function merged(edges: Edge[]): Edge[] {
  const byPair = new Map<string, Edge>();
  for (const e of edges) {
    const key = `${e.from} ${e.to}`;
    const before = byPair.get(key);
    if (!before) byPair.set(key, { ...e });
    else if (!before.text.split("; ").includes(e.text)) before.text += `; ${e.text}`;
  }
  return [...byPair.values()];
}

export const BOX = { width: 190, height: 58 };
const GAP = { x: 130, y: 34 };
const MARGIN = 24;
const HEAD = 30;

export interface Placed extends Node {
  x: number;
  y: number;
}
export interface Frame {
  id: string;
  name: string;
  x: number;
  y: number;
  width: number;
  height: number;
}
export interface Line extends Edge {
  path: string;
  /** Where its text stands. */
  x: number;
  y: number;
}
export interface Picture {
  width: number;
  height: number;
  nodes: Placed[];
  lines: Line[];
  frames: Frame[];
}

/** Places the components in columns along the arrows, or one column per boundary. */
export function layout(g: Graph): Picture {
  const columns = g.groups.length > 0 ? byGroup(g) : byDistance(g);
  const nodes: Placed[] = [];
  const top = MARGIN + (g.groups.length > 0 ? HEAD : 0);
  columns.forEach((ids, column) => {
    ids.forEach((id, row) => {
      const node = g.nodes.find((n) => n.id === id);
      if (node) nodes.push({ ...node, x: MARGIN + column * (BOX.width + GAP.x), y: top + row * (BOX.height + GAP.y) });
    });
  });
  const tallest = Math.max(1, ...columns.map((c) => c.length));
  const height = top + tallest * (BOX.height + GAP.y) - GAP.y + MARGIN;
  const at = new Map(nodes.map((n) => [n.id, n]));
  const frames = g.groups.map((group, column) => ({
    id: group.id,
    name: group.name,
    x: MARGIN / 2 + column * (BOX.width + GAP.x),
    y: MARGIN / 2,
    width: BOX.width + MARGIN,
    height: HEAD + MARGIN / 2 + Math.max(1, group.members.length) * (BOX.height + GAP.y) - GAP.y + MARGIN / 2,
  }));
  return {
    width: Math.max(1, columns.length) * (BOX.width + GAP.x) + 2 * MARGIN,
    height,
    nodes,
    lines: g.edges.flatMap((e) => {
      const from = at.get(e.from);
      const to = at.get(e.to);
      return from && to ? [{ ...e, ...line(from, to) }] : [];
    }),
    frames,
  };
}

function byGroup(g: Graph): string[][] {
  const inside = new Set(g.groups.flatMap((x) => x.members));
  const outside = g.nodes.map((n) => n.id).filter((id) => !inside.has(id));
  return [...g.groups.map((x) => x.members), ...(outside.length > 0 ? [outside] : [])];
}

/** Column = longest way from a start; an arrow back (a circle) does not push anything further. */
function byDistance(g: Graph): string[][] {
  const column = new Map<string, number>();
  const open = new Set<string>();
  const before = new Map<string, string[]>();
  g.edges.forEach((e) => before.set(e.to, [...(before.get(e.to) ?? []), e.from]));
  const place = (id: string): number => {
    const known = column.get(id);
    if (known !== undefined) return known;
    open.add(id);
    const own = Math.max(-1, ...(before.get(id) ?? []).filter((b) => !open.has(b)).map(place)) + 1;
    open.delete(id);
    column.set(id, own);
    return own;
  };
  const columns: string[][] = [];
  const linked = new Set(g.edges.flatMap((e) => [e.from, e.to]));
  for (const n of g.nodes.filter((x) => linked.has(x.id))) (columns[place(n.id)] ??= []).push(n.id);
  // Close to what they come from, so that fewer lines cross.
  for (let i = 1; i < columns.length; i++) {
    const last = columns[i - 1] ?? [];
    const rank = (id: string) => {
      const rows = (before.get(id) ?? []).map((b) => last.indexOf(b)).filter((r) => r >= 0);
      return rows.length === 0 ? last.length : rows.reduce((a, b) => a + b, 0) / rows.length;
    };
    columns[i] = [...(columns[i] ?? [])].sort((a, b) => rank(a) - rank(b));
  }
  // Components without a connection stand below, filling the width instead of one long column.
  const single = g.nodes.filter((x) => !linked.has(x.id)).map((x) => x.id);
  const wide = Math.max(columns.length, Math.min(4, single.length), 1);
  const filled = Array.from({ length: wide }, (_, i) => [...(columns[i] ?? [])]);
  for (const id of single) filled.reduce((a, b) => (b.length < a.length ? b : a)).push(id);
  return filled;
}

function line(from: Placed, to: Placed): { path: string; x: number; y: number } {
  const middle = BOX.height / 2;
  if (from.x === to.x) {
    // Same column, or the component itself: around the right side.
    const x = from.x + BOX.width;
    const bow = x + 46;
    const [a, b] = [from.y + middle - 8, to.y + middle + 8];
    return { path: `M ${n(x)} ${n(a)} C ${n(bow)} ${n(a)} ${n(bow)} ${n(b)} ${n(x)} ${n(b)}`, x: bow - 8, y: (a + b) / 2 };
  }
  const right = to.x > from.x;
  const shift = right ? -6 : 6; // there and back do not lie on each other
  const [x1, y1] = [right ? from.x + BOX.width : from.x, from.y + middle + shift];
  const [x2, y2] = [right ? to.x : to.x + BOX.width, to.y + middle + shift];
  const half = (x1 + x2) / 2;
  return { path: `M ${n(x1)} ${n(y1)} C ${n(half)} ${n(y1)} ${n(half)} ${n(y2)} ${n(x2)} ${n(y2)}`, x: half, y: (y1 + y2) / 2 };
}

const n = (value: number) => String(Math.round(value * 10) / 10);

/** The same view as Mermaid text. Ids are our own, and names are quoted, so a name is never code. */
export function mermaid(model: Model, view: View): string {
  const g = graph(model, view);
  const id = new Map(g.nodes.map((node, i) => [node.id, `n${String(i + 1)}`]));
  const quoted = (text: string) => `"${text.replaceAll(/[^\p{L}\p{N} .,_:;()+/-]/gu, (c) => `#${String(c.codePointAt(0))};`)}"`;
  const box = (node: Node) => `${id.get(node.id) ?? ""}[${quoted(`${node.name} (${node.kind})`)}]`;
  const inside = new Set(g.groups.flatMap((x) => x.members));
  return [
    "flowchart LR",
    ...g.groups.flatMap((group, i) => [
      `  subgraph b${String(i + 1)}[${quoted(group.name)}]`,
      ...g.nodes.filter((x) => group.members.includes(x.id)).map((x) => `    ${box(x)}`),
      "  end",
    ]),
    ...g.nodes.filter((x) => !inside.has(x.id)).map((x) => `  ${box(x)}`),
    ...g.edges.map((e) => `  ${id.get(e.from) ?? ""} -->|${quoted(e.text)}| ${id.get(e.to) ?? ""}`),
    "",
  ].join("\n");
}

/** In words, for people who do not see the picture. */
export function inWords(model: Model, view: View): string[] {
  const g = graph(model, view);
  return [
    ...g.groups.map((x) => `Inside “${x.name}”: ${x.members.map((m) => nameOf(model, m)).join(", ") || "nothing"}`),
    ...g.edges.map((e) => `${nameOf(model, e.from)} → ${nameOf(model, e.to)}: ${e.text}`),
  ];
}
