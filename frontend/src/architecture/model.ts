import type { Schemas } from "../api/client";

export type NewVersion = Schemas["NewArchitectureVersion"];
export type Element = NewVersion["elements"][number];
export type Relationship = NewVersion["relationships"][number];
export type Flow = NewVersion["dataFlows"][number];
export type Boundary = NewVersion["trustBoundaries"][number];

/** The parts of a model, without who said what: that is for the platform to record. */
export interface Model {
  elements: Element[];
  relationships: Relationship[];
  dataFlows: Flow[];
  trustBoundaries: Boundary[];
}

export const EMPTY: Model = { elements: [], relationships: [], dataFlows: [], trustBoundaries: [] };

export const ELEMENT_TYPES: Element["type"][] = [
  "business_function", "payment_function", "application", "service", "api", "database", "mobile_application", "sdk",
  "cloud_resource", "network_component", "hsm", "secure_element", "cryptographic_component", "external_system",
  "third_party_service_provider", "deployment_environment",
];
/** The kinds of connection and how they read between two components. */
export const CONNECTIONS: Record<Relationship["type"], string> = {
  communicates_with: "Communicates with",
  depends_on: "Depends on",
  authenticates_to: "Authenticates to",
  cryptographic_dependency: "Uses keys of",
  security_impacting: "Can affect the security of",
  hosted_on: "Hosted on",
  managed_by: "Managed by",
};
export const RELATIONSHIP_TYPES = Object.keys(CONNECTIONS) as Relationship["type"][];
export const DATA_TYPES: Flow["dataTypes"] = [
  "pan", "truncated_pan", "sad", "pin_block", "cryptographic_key", "token", "personal_data", "credentials", "other",
];

/** The next free number: a part that was taken out does not give its number to another one. */
export function nextId(prefix: string, used: string[]): string {
  const numbers = used.filter((id) => id.startsWith(`${prefix}-`)).map((id) => Number(id.slice(prefix.length + 1)));
  return `${prefix}-${String(Math.max(0, ...numbers) + 1)}`;
}

export function idsOf(model: Model): string[] {
  return [
    ...model.elements.map((e) => e.elementId),
    ...model.relationships.map((r) => r.relationshipId),
    ...model.dataFlows.map((f) => f.flowId),
    ...model.trustBoundaries.map((b) => b.boundaryId),
  ];
}

export function nameOf(model: Model, id: string): string {
  return model.elements.find((e) => e.elementId === id)?.name ?? id;
}

/** The data flows a component is part of; it can only go once it is in none. */
export function flowsWith(model: Model, elementId: string): Flow[] {
  return model.dataFlows.filter((f) => f.path.includes(elementId));
}

/** Takes a component out, with its connections and its places inside boundaries. */
export function without(model: Model, elementId: string): Model {
  return {
    elements: model.elements.filter((e) => e.elementId !== elementId),
    relationships: model.relationships.filter((r) => r.from !== elementId && r.to !== elementId),
    dataFlows: model.dataFlows,
    trustBoundaries: model.trustBoundaries.map((b) => ({ ...b, members: b.members.filter((m) => m !== elementId) })),
  };
}
