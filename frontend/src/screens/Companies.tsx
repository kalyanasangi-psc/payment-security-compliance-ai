import { useState } from "react";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import type { Membership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";
import { day } from "./People";

type Invitation = Schemas["GuestInvitation"];

/** The companies a person belongs to, and invitations from others. */
export function Companies() {
  const memberships = useLoad<Membership[]>("/me/memberships");
  const invitations = useLoad<Invitation[]>("/me/invitations");
  const [done, setDone] = useState("");
  return (
    <>
      <ScreenTitle>My companies</ScreenTitle>
      <p role="status">{done}</p>
      <h2>Invitations for me</h2>
      <Load of={invitations}>
        {(all) =>
          all.length === 0 ? (
            <p>There is no open invitation for your email address.</p>
          ) : (
            all.map((i) => (
              <PasskeyForm
                key={i.invitationId}
                title={`Invitation of ${i.tenantName}`}
                statement={`I accept the invitation of ${i.tenantName}.`}
                path={`/me/invitations/${encodeId(i.invitationId)}/acceptance`}
                body={{}}
                terms={{
                  approval: { action: "acceptInvitation", resourceType: "invitation", resourceId: i.invitationId },
                }}
                onDone={() => {
                  setDone(`You accepted the invitation of ${i.tenantName}. You find the company below.`);
                  invitations.reload();
                  memberships.reload();
                }}
              >
                <dl>
                  <dt>Your role</dt>
                  <dd>{i.roles.map(label).join(", ")}</dd>
                  <dt>Access to</dt>
                  <dd>
                    {i.assessmentCount != null
                      ? `${String(i.assessmentCount)} ${i.assessmentCount === 1 ? "assessment" : "assessments"} only`
                      : i.productCount == null
                        ? "Everything in the company"
                        : `${String(i.productCount)} ${i.productCount === 1 ? "product" : "products"}`}
                  </dd>
                  <dt>Access until</dt>
                  <dd>{day(i.validTo)}</dd>
                  <dt>Accept until</dt>
                  <dd>{day(i.expiresAt)}</dd>
                </dl>
              </PasskeyForm>
            ))
          )
        }
      </Load>
      <h2>Where I have access</h2>
      <Load of={memberships}>{(all) => all.map((m) => <Company key={m.membershipId} membership={m} />)}</Load>
    </>
  );
}

const SWITCH = "/auth/active-membership";
// Nothing of the company shown until now may stay: the page starts anew.
const startAnew = () => {
  window.location.assign("/");
};

function Company({ membership: m }: { membership: Membership }) {
  const [entering, setEntering] = useState(false);
  const { submit, busy, error } = useSubmit(SWITCH, startAnew);
  const body = { membershipId: m.membershipId };
  return (
    <section className="panel" aria-label={m.tenantName}>
      <h3>{m.tenantName}</h3>
      <p>
        {m.roles.map(label).join(", ")}
        {m.validTo && `, until ${day(m.validTo)}`}
      </p>
      {error && <Failure error={error} />}
      {m.active ? (
        <p>
          <strong>You are working here now.</strong>
        </p>
      ) : entering ? (
        <PasskeyForm
          title={`Enter ${m.tenantName}`}
          statement={`I enter ${m.tenantName} as a guest.`}
          path={SWITCH}
          body={body}
          terms={{
            approval: { action: "switchActiveMembership", resourceType: "membership", resourceId: m.membershipId },
          }}
          onDone={startAnew}
        />
      ) : (
        <button
          type="button"
          aria-disabled={busy}
          onClick={() => {
            // A company of one's own needs no passkey; for others Core asks for one.
            if (m.kind !== "member") setEntering(true);
            else if (!busy) void submit(body);
          }}
        >
          Go to {m.tenantName}
        </button>
      )}
    </section>
  );
}
