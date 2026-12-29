import type { ReactNode } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit, type Terms } from "../api/hooks";
import { Failure, Load } from "./parts";

/** The one way to confirm something with a passkey: says what is confirmed, then asks for it. */
export function PasskeyForm(props: {
  title: string;
  /** What the person confirms, in a sentence. */
  statement: string;
  path: string;
  body: unknown;
  terms: Terms & Required<Pick<Terms, "approval">>;
  /** False while something the browser cannot check is missing. */
  ready?: boolean;
  children?: ReactNode;
  onDone: () => void;
}) {
  const { ready = true } = props;
  const passkeys = useLoad<Schemas["WebAuthnCredential"][]>("/me/webauthn/credentials");
  const { submit, busy, error } = useSubmit(props.path, props.onDone, props.terms);
  return (
    <form
      className="panel"
      aria-label={props.title}
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy && ready) void submit(props.body);
      }}
    >
      <h2>{props.title}</h2>
      <Load of={passkeys}>
        {(all) =>
          all.some((c) => c.status === "active") ? (
            <>
              {/* What was read is what is confirmed: nothing changes while the passkey is asked for. */}
              <fieldset disabled={busy}>{props.children}</fieldset>
              <p>
                <strong>{props.statement}</strong>
              </p>
              {error && <Failure error={error} />}
              <button type="submit" className="primary" aria-disabled={busy || !ready}>
                Confirm with your passkey
              </button>
            </>
          ) : (
            <p>
              This has to be confirmed with a passkey, and you have none yet.{" "}
              <Link to="/passkeys">Add a passkey</Link>
            </p>
          )
        }
      </Load>
    </form>
  );
}
