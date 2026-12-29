import { useState } from "react";
import { remove, type ApiError, type Schemas } from "../api/client";
import { asApiError, usePages } from "../api/hooks";
import { label } from "../ui/labels";
import { Failure, PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { day, limitedTo } from "./People";

type Invitation = Schemas["InvitationPage"]["items"][number];

/** Whom the company invited and who has not come yet. */
export function Invitations() {
  const pages = usePages<Invitation>("/invitations");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const [done, setDone] = useState("");
  const withdraw = async (i: Invitation) => {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    setDone("");
    try {
      await remove(`/invitations/${encodeId(i.invitationId)}`, {});
      setDone(`The invitation of ${i.email} was withdrawn.`);
      pages.first.reload();
    } catch (failure) {
      setError(asApiError(failure));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <ScreenTitle>Open invitations</ScreenTitle>
      <p role="status">{done}</p>
      {error && <Failure error={error} />}
      <PagedList pages={pages} empty="No invitation is open.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Open invitations, newest first</caption>
              <thead>
                <tr>
                  <th scope="col">Person</th>
                  <th scope="col">Roles</th>
                  <th scope="col">Access to</th>
                  <th scope="col">Access until</th>
                  <th scope="col">Can be accepted until</th>
                  <th scope="col">Invited by</th>
                  <th scope="col">Actions</th>
                </tr>
              </thead>
              <tbody>
                {items.map((i) => (
                  <tr key={i.invitationId}>
                    <th scope="row">
                      {i.email}
                      <p className="hint">{label(i.kind)}</p>
                    </th>
                    <td>{i.roles.map(label).join(", ")}</td>
                    <td>{limitedTo(i.productIds)}</td>
                    <td>{day(i.validTo)}</td>
                    <td>{i.expired ? "Expired" : day(i.expiresAt)}</td>
                    <td>{i.createdBy ?? "The platform"}</td>
                    <td>
                      <button
                        type="button"
                        aria-disabled={busy}
                        aria-label={`Withdraw the invitation of ${i.email}`}
                        onClick={() => void withdraw(i)}
                      >
                        Withdraw
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </PagedList>
    </>
  );
}
