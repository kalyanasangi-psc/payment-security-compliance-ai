import { ApiError, get, post, remove, type Schemas } from "./client";

/** What is confirmed: the names of Core's step-up binding (ADR-0032 section 4). */
export interface Subject {
  action: string;
  resourceType: string;
  resourceId: string;
}

type Credential = Schemas["WebAuthnCredential"];
const MINE = "/me/webauthn/credentials";

/**
 * Canonical JSON as in Core's CanonicalJson: sorted keys, no spaces. The names in our requests are
 * ASCII, where the order of JavaScript is the order of code points.
 */
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (typeof value === "object" && value !== null) {
    const fields = Object.entries(value as Record<string, unknown>).sort(([a], [b]) => (a < b ? -1 : 1));
    return `{${fields.map(([key, field]) => `${JSON.stringify(key)}:${canonical(field)}`).join(",")}}`;
  }
  return JSON.stringify(value);
}

/** The digest that ties a confirmation to one request; both sides compute it from the request. */
export async function digest(subject: Subject, body: unknown): Promise<string> {
  // As it is sent: without fields that have no value.
  const sent: unknown = JSON.parse(JSON.stringify(body ?? {}));
  const { action, resourceType, resourceId } = subject;
  const text = canonical({ action, resourceType, resourceId, body: sent });
  const hash = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(hash)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

function requireSupport(): void {
  if (typeof PublicKeyCredential === "undefined" || !("parseRequestOptionsFromJSON" in PublicKeyCredential)) {
    throw new ApiError(0, "PASSKEY_UNSUPPORTED", "This browser cannot use passkeys. Please use a current browser.");
  }
}

/** Runs the browser's passkey dialog; whatever ends it without a passkey sends nothing. */
async function prompt(open: () => Promise<BrowserCredential | null>): Promise<BrowserCredential> {
  let credential: BrowserCredential | null = null;
  try {
    credential = await open();
  } catch (error) {
    if (error instanceof DOMException && error.name === "InvalidStateError") {
      throw new ApiError(0, "PASSKEY_EXISTS", "This device already has a passkey for your account.");
    }
  }
  if (credential === null) {
    throw new ApiError(0, "PASSKEY_CANCELLED", "The passkey was not used, or it took too long. Nothing was sent.");
  }
  return credential;
}
type BrowserCredential = Awaited<ReturnType<CredentialsContainer["get"]>>;

/** Asks for a passkey for exactly this request; returns the value of X-Step-Up-Assertion. */
export async function confirmWithPasskey(subject: Subject, body: unknown): Promise<string> {
  requireSupport();
  const challenge = await post<{ publicKeyOptions: Schemas["WebAuthnRequestOptions"] }>(
    "/step-up/challenges",
    { ...subject, resourceDigest: await digest(subject, body) },
    crypto.randomUUID(),
  );
  const publicKey = PublicKeyCredential.parseRequestOptionsFromJSON(
    challenge.publicKeyOptions as unknown as PublicKeyCredentialRequestOptionsJSON,
  );
  const used = await prompt(() => navigator.credentials.get({ publicKey }));
  // Base64 fields and names only, so every character is one byte.
  return btoa(JSON.stringify(used)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

/** Creates a passkey and adds it. Whoever has one already confirms the new one with it. */
export async function addPasskey(name: string): Promise<void> {
  requireSupport();
  const options = await post<Schemas["WebAuthnCreationOptions"]>(
    "/me/webauthn/registration-options",
    {},
    crypto.randomUUID(),
  );
  const publicKey = PublicKeyCredential.parseCreationOptionsFromJSON(
    options.publicKey as unknown as PublicKeyCredentialCreationOptionsJSON,
  );
  const created = await prompt(() => navigator.credentials.create({ publicKey }));
  const body = {
    registrationId: options.registrationId,
    label: name,
    credential: JSON.parse(JSON.stringify(created)) as unknown,
  };
  const existing = (await get<Credential[]>(MINE)).some((c) => c.status === "active");
  const headers: Record<string, string> = {};
  if (existing) {
    headers["X-Step-Up-Assertion"] = await confirmWithPasskey(
      {
        action: "registerWebAuthnCredential",
        resourceType: "webauthn_credential",
        resourceId: options.registrationId,
      },
      body,
    );
  }
  await post(MINE, body, crypto.randomUUID(), headers);
}

export async function removePasskey(credentialId: string): Promise<void> {
  const assertion = await confirmWithPasskey(
    { action: "revokeWebAuthnCredential", resourceType: "webauthn_credential", resourceId: credentialId },
    {},
  );
  await remove(`${MINE}/${encodeURIComponent(credentialId)}`, { "X-Step-Up-Assertion": assertion });
}
