import { useState } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { PagedList, ScreenTitle } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

type Member = Schemas["TenantMember"];

export function limitedTo(productIds: string[] | null | undefined): string {
  if (!productIds) return "All products";
  return productIds.length === 1 ? "1 product" : `${String(productIds.length)} products`;
}

export const day = (time: string | null | undefined) => (time ? new Date(time).toLocaleDateString() : "No end");

/** Everybody with access to the company. */
export function People() {
  const membership = useMembership();
  const pages = usePages<Member>("/memberships");
  const [leaving, setLeaving] = useState<Member>();
  const [done, setDone] = useState("");
  const admin = may(membership, "grantMembership");
  return (
    <>
      <ScreenTitle>People</ScreenTitle>
      {admin && (
        <p>
          <Link className="button primary" to="/administration/people/invite">
            Invite somebody
          </Link>
        </p>
      )}
      <p role="status">{done}</p>
      {leaving && (
        <PasskeyForm
          key={leaving.membershipId}
          title={`Withdraw the access of ${leaving.email}`}
          statement={`${leaving.email} loses access to this company now and is signed out. What they did stays.`}
          path={`/memberships/${encodeId(leaving.membershipId)}`}
          body={{}}
          terms={{
            remove: true,
            approval: { action: "revokeMembership", resourceType: "membership", resourceId: leaving.membershipId },
          }}
          onDone={() => {
            setDone(`The access of ${leaving.email} was withdrawn.`);
            setLeaving(undefined);
            pages.first.reload();
          }}
        >
          <button
            type="button"
            onClick={() => {
              setLeaving(undefined);
            }}
          >
            Keep the access
          </button>
        </PasskeyForm>
      )}
      <PagedList pages={pages} empty="Nobody has access.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">People with access to the company</caption>
              <thead>
                <tr>
                  <th scope="col">Person</th>
                  <th scope="col">Roles</th>
                  <th scope="col">Access to</th>
                  <th scope="col">Until</th>
                  <th scope="col">Passkeys</th>
                  {admin && <th scope="col">Actions</th>}
                </tr>
              </thead>
              <tbody>
                {items.map((m) => (
                  <tr key={m.membershipId}>
                    <th scope="row">
                      {m.email}
                      <p className="hint">{label(m.kind)}</p>
                    </th>
                    <td>{m.roles.map(label).join(", ")}</td>
                    <td>{limitedTo(m.productIds)}</td>
                    <td>{m.ended ? `Ended ${day(m.validTo)}` : day(m.validTo)}</td>
                    <td>{m.activeCredentials ?? 0}</td>
                    {admin && (
                      <td>
                        {!m.ended && m.membershipId !== membership.membershipId && (
                          <button
                            type="button"
                            aria-label={`Withdraw the access of ${m.email}`}
                            onClick={() => {
                              setDone("");
                              setLeaving(m);
                            }}
                          >
                            Withdraw
                          </button>
                        )}
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </PagedList>
      {admin && (
        <p className="hint">
          Roles and products of a person cannot be changed: withdraw the access and invite the person again.
        </p>
      )}
    </>
  );
}
