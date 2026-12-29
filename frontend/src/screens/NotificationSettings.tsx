import { useState } from "react";
import { patch, type ApiError, type Schemas } from "../api/client";
import { asApiError, useLoad } from "../api/hooks";
import { Failure, Load, ScreenTitle } from "../ui/parts";

type Preferences = Schemas["NotificationPreferences"];

/** Which notices also come as an email. */
export function NotificationSettings() {
  const loaded = useLoad<Preferences>("/notification-preferences");
  const [saved, setSaved] = useState<Preferences>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const choose = async (kind: string, email: boolean) => {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    try {
      setSaved(await patch<Preferences>("/notification-preferences", { email: { [kind]: email } }, "*"));
    } catch (failure) {
      setError(asApiError(failure));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <ScreenTitle>Email settings</ScreenTitle>
      <p>
        Every notice is shown under Notifications. An email says only that there is something new, in which company, and
        where to sign in. You get at most one email an hour of each kind; security emails always come at once.
      </p>
      {error && <Failure error={error} />}
      <Load of={loaded}>
        {(first) => {
          const now = saved ?? first;
          return (
            <>
              {!now.emailEnabled && <p className="warning">This installation sends no emails at the moment.</p>}
              <fieldset>
                <legend>Send me an email when</legend>
                {now.items.map((p) => (
                  <label key={p.kind} className="choice">
                    <input
                      type="checkbox"
                      checked={p.email}
                      disabled={!p.changeable}
                      onChange={(e) => void choose(p.kind, e.target.checked)}
                    />
                    {p.text}
                    {!p.changeable && " (security, always sent)"}
                  </label>
                ))}
              </fieldset>
            </>
          );
        }}
      </Load>
    </>
  );
}
