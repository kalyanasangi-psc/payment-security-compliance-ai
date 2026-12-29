import { useState } from "react";
import type { ApiError, Schemas } from "../api/client";
import { asApiError, useLoad, useSubmit } from "../api/hooks";
import { addPasskey, removePasskey } from "../api/passkey";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle, TextArea, TextField } from "../ui/parts";

type Passkey = Schemas["WebAuthnCredential"];

export function Passkeys() {
  const passkeys = useLoad<Passkey[]>("/me/webauthn/credentials");
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const [done, setDone] = useState("");
  const run = async (step: () => Promise<void>, text: string) => {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    setDone("");
    try {
      await step();
      setName("");
      setDone(text);
      if (passkeys.status === "ready") passkeys.reload();
    } catch (failure) {
      setError(asApiError(failure));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <ScreenTitle>My passkeys</ScreenTitle>
      <p>
        Approvals are confirmed with a passkey: your fingerprint, your face or the PIN of your device or security key. It
        stays on your device.
      </p>
      <p role="status">{done}</p>
      {error && <Failure error={error} />}
      {error?.code === "ENROLMENT_NOT_ALLOWED" && (
        <p>
          <a className="button" href="/api/v1/auth/login?reauth=true">
            Sign in again
          </a>
        </p>
      )}
      <Load of={passkeys}>
        {(all) => {
          const usable = all.filter((p) => p.status !== "revoked");
          return (
            <>
              {usable.length === 0 ? (
                <p>You have no passkey yet. Add the first one within 5 minutes after signing in.</p>
              ) : (
                <div className="scroll">
                  <table>
                    <caption className="visually-hidden">Your passkeys</caption>
                    <thead>
                      <tr>
                        <th scope="col">Name</th>
                        <th scope="col">State</th>
                        <th scope="col">Added</th>
                        <th scope="col">Last used</th>
                        <th scope="col">Actions</th>
                      </tr>
                    </thead>
                    <tbody>
                      {usable.map((p) => (
                        <tr key={p.credentialId}>
                          <th scope="row">{p.label ?? "Without a name"}</th>
                          <td>{label(p.status)}</td>
                          <td>{new Date(p.createdAt).toLocaleDateString()}</td>
                          <td>{p.lastUsedAt ? new Date(p.lastUsedAt).toLocaleDateString() : "Never"}</td>
                          <td>
                            {usable.length > 1 && (
                              <button
                                type="button"
                                aria-disabled={busy}
                                aria-label={`Remove ${p.label ?? "passkey without a name"}`}
                                onClick={() => void run(() => removePasskey(p.credentialId), "The passkey was removed.")}
                              >
                                Remove
                              </button>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
              <form
                className="panel"
                aria-labelledby="add-passkey"
                onSubmit={(e) => {
                  e.preventDefault();
                  void run(() => addPasskey(name.trim()), "The passkey was added.");
                }}
              >
                <h2 id="add-passkey">Add a passkey</h2>
                <TextField label="Name, for example “Work laptop”" value={name} maxLength={64} onChange={setName} />
                <button type="submit" className="primary" aria-disabled={busy}>
                  Add a passkey
                </button>
              </form>
              {usable.length > 0 && <Lost />}
            </>
          );
        }}
      </Load>
    </>
  );
}

/** For whoever cannot use any of their passkeys: an administrator has to allow a new one. */
function Lost() {
  const [reason, setReason] = useState("");
  const [asked, setAsked] = useState(false);
  const { submit, busy, error } = useSubmit("/me/step-up-recovery", () => {
    setAsked(true);
  });
  return (
    <details>
      <summary>I lost my passkey</summary>
      {asked ? (
        <p role="status">
          Your administrators were told. One of them will contact you to make sure that it is you. 24 hours after the
          approval you can sign in and add a new passkey.
        </p>
      ) : (
        <form
          aria-label="I lost my passkey"
          onSubmit={(e) => {
            e.preventDefault();
            if (!busy) void submit({ reason: reason.trim() });
          }}
        >
          <TextArea label="What happened?" maxLength={500} value={reason} onChange={setReason} />
          {error && <Failure error={error} />}
          <button type="submit" aria-disabled={busy}>
            Ask for a new passkey
          </button>
        </form>
      )}
    </details>
  );
}
