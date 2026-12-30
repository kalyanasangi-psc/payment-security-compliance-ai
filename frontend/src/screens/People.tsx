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

export function limitedTo(access: { productIds?: string[] | null; assessmentIds?: string[] | null }): string {
  const { productIds, assessmentIds } = access;
  if (assessmentIds) return assessmentIds.length === 1 ? "1 assessment" : `${String(assessmentIds.length)} assessments`;
  if (!productIds) return "All products";
  return productIds.length === 1 ? "1 product" : `${String(productIds.length)} products`;
}

export const day = (time: string | null | undefined) => (time ? new Date(time).toLocaleDateString() : "No end");

const canSign = (m: Member) =>
  !m.ended && !m.productIds && m.roles.some((r) => r === "org_admin" || r === "security_manager");

/** Two administrators name who signs for security tests; one is enough to end it. */
function NameSignatory(props: { member: Member; close: () => void; done: (text: string) => void }) {
  const { member: m } = props;
  const me = m.membershipId === useMembership().membershipId;
  const names = !me && (m.testingSignatory === "none" || (m.testingSignatory === "proposed" && !m.signatoryProposedByMe));
  const [ending, setEnding] = useState(false);
  const ends = ending || !names;
  const first = m.testingSignatory === "none";
  return (
    <PasskeyForm
      title={ends ? `${m.email} no longer signs for security tests` : `${m.email} signs for security tests`}
      statement={
        ends
          ? `${m.email} can no longer sign permissions for security tests. Permissions that were approved already stay.`
          : `${m.email} may permit security tests in the name of this company.`
      }
      path={`/memberships/${encodeId(m.membershipId)}/testing-signatory`}
      body={{ decision: ends ? "reject" : "approve" }}
      terms={{
        approval: { action: "designateTestingSignatory", resourceType: "membership", resourceId: m.membershipId },
      }}
      onDone={() => {
        props.done(
          ends
            ? `${m.email} no longer signs for security tests.`
            : first
              ? `${m.email} was proposed. A second administrator has to confirm this.`
              : `${m.email} may now sign for security tests.`,
        );
      }}
    >
      {!ends && <p>{first ? "A second administrator has to confirm this." : "Another administrator proposed this."}</p>}
      {names && !first && !ending && (
        <button
          type="button"
          onClick={() => {
            setEnding(true);
          }}
        >
          Refuse instead
        </button>
      )}{" "}
      <button type="button" onClick={props.close}>
        Cancel
      </button>
    </PasskeyForm>
  );
}

/** Everybody with access to the company. */
export function People() {
  const membership = useMembership();
  const pages = usePages<Member>("/memberships");
  const [leaving, setLeaving] = useState<Member>();
  const [naming, setNaming] = useState<Member>();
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
          statement={`${leaving.email} loses access to this company now and is signed out. What they did stays, also permissions for security tests that they signed; withdraw those under “Tests” of the assessment.`}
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
      {naming && (
        <NameSignatory
          key={naming.membershipId}
          member={naming}
          close={() => {
            setNaming(undefined);
          }}
          done={(text) => {
            setDone(text);
            setNaming(undefined);
            pages.first.reload();
          }}
        />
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
                    <td>
                      {m.roles.map(label).join(", ")}
                      {m.testingSignatory === "confirmed" && <p className="hint">Signs permissions for security tests</p>}
                      {m.testingSignatory === "proposed" && (
                        <p className="hint">Proposed to sign for security tests; a second administrator has to confirm</p>
                      )}
                    </td>
                    <td>{limitedTo(m)}</td>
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
                        {canSign(m) && (m.membershipId !== membership.membershipId || m.testingSignatory !== "none") && (
                          <button
                            type="button"
                            aria-label={`Test signatory: ${m.email}`}
                            onClick={() => {
                              setDone("");
                              setNaming(m);
                            }}
                          >
                            Test signatory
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
          Roles and access of a person cannot be changed: withdraw the access and invite the person again.
        </p>
      )}
    </>
  );
}
