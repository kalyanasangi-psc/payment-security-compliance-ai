import type { components } from "./schema";

/** Types come from the API contract (tools/api-types); never write them by hand. */
export type Schemas = components["schemas"];

/** What Core answered instead of the expected result, or that it could not be reached. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly reference: string | undefined = undefined,
    /** The single reasons of a refusal, by stable code. */
    readonly reasons: Schemas["Violation"][] = [],
    /** The accepted evidence that is the same file (EVIDENCE_KNOWN). */
    readonly known: { evidenceId: string; assessmentId: string } | undefined = undefined,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

const BASE = "/api/v1";
const UNREACHABLE = "The service cannot be reached. Check your connection and try again.";

// Kept in memory only: nothing about the session goes into browser storage (ADR-0028).
let csrfToken: string | undefined;
let sessionEnded: () => void = () => undefined;
let sessionChanged: () => void = () => undefined;
// The membership this page shows. The session cookie is shared by all tabs, so it can change under us.
let shownMembership: string | undefined;

/** Called whenever Core answers 401: the session ended or never existed. */
export function onSessionEnded(listener: () => void): void {
  sessionEnded = listener;
}

/** Called when another tab signed in as someone else or entered another company. */
export function onSessionChanged(listener: () => void): void {
  sessionChanged = listener;
}

export function showsMembership(membershipId: string): void {
  shownMembership = membershipId;
}

export function forgetSession(): void {
  csrfToken = undefined;
  shownMembership = undefined;
}

/** Fails if the session no longer belongs to the membership this page shows. */
export async function checkSession(): Promise<void> {
  if (shownMembership === undefined) return;
  const shown = shownMembership;
  const active = (await get<Schemas["Membership"][]>("/me/memberships")).find((m) => m.active);
  if (active?.membershipId !== shown) {
    forgetSession();
    sessionChanged();
    throw new ApiError(0, "SESSION_CHANGED", "You signed in differently in another tab. Nothing was sent.");
  }
}

async function send(path: string, init: RequestInit): Promise<Response> {
  let response: Response;
  try {
    response = await fetch(BASE + path, { ...init, credentials: "same-origin", redirect: "error" });
  } catch {
    throw new ApiError(0, "UNREACHABLE", UNREACHABLE);
  }
  if (response.ok) {
    return response;
  }
  const error = await problem(response);
  if (error.status === 401) {
    forgetSession();
    sessionEnded();
  }
  throw error;
}

/** Reads problem+json; anything else (a gateway's page, for example) is not shown. */
async function problem(response: Response): Promise<ApiError> {
  let body: Partial<Schemas["Problem"]> = {};
  if (response.headers.get("Content-Type")?.includes("json")) {
    body = ((await response.json().catch(() => null)) ?? {}) as Partial<Schemas["Problem"]>;
  }
  const reasons = (body.violations ?? []).map((v) => ({ code: v.code ?? "", message: v.message ?? "" }));
  const message = body.detail ?? body.title ?? "The request failed.";
  const code = body.code ?? `HTTP_${String(response.status)}`;
  const { evidenceId, assessmentId } = body as Record<string, unknown>;
  const known =
    typeof evidenceId === "string" && typeof assessmentId === "string" ? { evidenceId, assessmentId } : undefined;
  return new ApiError(response.status, code, message, body.correlationId, reasons, known);
}

export async function get<T>(path: string, signal?: AbortSignal): Promise<T> {
  const response = await send(path, { signal: signal ?? null });
  return json<T>(response);
}

async function json<T>(response: Response): Promise<T> {
  try {
    return (await response.json()) as T;
  } catch {
    throw new ApiError(response.status, "NOT_JSON", "The service gave an answer that cannot be read.");
  }
}

/**
 * Core issues a new token at every sign-in and change of company, so a token fetched before the
 * check can only be used in the session that was checked.
 */
async function csrf(): Promise<string> {
  if (csrfToken === undefined) {
    const { token } = await get<{ token: string }>("/auth/csrf");
    await checkSession();
    csrfToken = token;
  }
  return csrfToken;
}

/**
 * A state-changing request. The caller keeps `idempotencyKey` for as long as it repeats the same
 * request, so that a lost answer never creates something twice.
 */
export function post<T>(
  path: string,
  body: unknown,
  idempotencyKey: string,
  headers: Record<string, string> = {},
): Promise<T> {
  return change<T>("POST", path, body, { ...headers, "Idempotency-Key": idempotencyKey });
}

export function remove(path: string, headers: Record<string, string>): Promise<void> {
  return change<undefined>("DELETE", path, undefined, headers);
}

/** Sets something that can be repeated without harm. */
export function put<T = undefined>(
  path: string,
  body: unknown = {},
  headers: Record<string, string> = {},
): Promise<T> {
  return change<T>("PUT", path, body, headers);
}

/** Changes what was read with `etag`; Core refuses it (412) if someone else changed it since. */
export function patch<T>(path: string, body: unknown, etag: string): Promise<T> {
  return change<T>("PATCH", path, body, { "If-Match": etag });
}

async function change<T>(method: string, path: string, body: unknown, headers: Record<string, string>): Promise<T> {
  const attempt = async (): Promise<Response> =>
    send(path, {
      method,
      headers: { ...headers, "Content-Type": "application/json", "X-CSRF-Token": await csrf() },
      body: JSON.stringify(body),
    });
  let response: Response;
  try {
    response = await attempt();
  } catch (error) {
    // The token changes when the session is renewed, for example in another tab: fetch it once anew.
    if (!(error instanceof ApiError) || error.code !== "CSRF_OR_ACCESS_DENIED") {
      throw error;
    }
    csrfToken = undefined;
    response = await attempt();
  }
  return response.status === 204 ? (undefined as T) : json<T>(response);
}

export async function signOut(): Promise<void> {
  await post("/auth/logout", {}, crypto.randomUUID());
  forgetSession();
}
