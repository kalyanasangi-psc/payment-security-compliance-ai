import { useState } from "react";
import type { Schemas } from "../api/client";
import { useAll, usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { actionLabel, label } from "../ui/labels";
import { DateField, PagedList, ScreenTitle, SelectField } from "../ui/parts";

type Event = Schemas["AuditEventPage"]["items"][number];

/** What people look for most; the list itself shows every action. */
const ACTIONS = [
  "login",
  "logout",
  "grantMembership",
  "revokeMembership",
  "cancelInvitation",
  "acceptInvitation",
  "switchActiveMembership",
  "registerWebAuthnCredential",
  "revokeWebAuthnCredential",
  "decideStepUpRecovery",
  "createOrganization",
  "createProduct",
  "createEnvironment",
  "createAssessment",
  "requestCompletion",
  "decideReview",
  "acceptRequirementConclusion",
  "getEvidenceContent",
];

/** The start of a day (or of the day after it) where the reader is, as Core wants it. */
function start(date: string, days = 0): string | undefined {
  if (date === "") return undefined;
  const time = new Date(`${date}T00:00:00`);
  time.setDate(time.getDate() + days);
  return time.toISOString();
}

export function ActivityLog() {
  const membership = useMembership();
  const [person, setPerson] = useState("");
  const [action, setAction] = useState("");
  const [outcome, setOutcome] = useState("");
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const query = new URLSearchParams();
  const chosen = { actorUserId: person, action, outcome, from: start(from), to: start(to, 1) };
  for (const [name, value] of Object.entries(chosen)) if (value) query.set(name, value);
  const filter = query.toString();
  const pages = usePages<Event>(`/audit-events${filter && `?${filter}`}`);
  return (
    <>
      <ScreenTitle>Activity log</ScreenTitle>
      <p>Who did what in this company, newest first. Nobody can change or delete these entries.</p>
      <div className="filters">
        {may(membership, "listTenantMemberships") && <PersonFilter value={person} onChange={setPerson} />}
        <SelectField
          label="Action"
          value={action}
          empty="All actions"
          options={ACTIONS.map((a) => ({ value: a, text: actionLabel(a) }))}
          onChange={setAction}
        />
        <SelectField
          label="Result"
          value={outcome}
          empty="All results"
          options={["success", "denied", "failure"].map((o) => ({ value: o, text: label(o) }))}
          onChange={setOutcome}
        />
        <DateField label="From" value={from} required={false} onChange={setFrom} />
        <DateField label="Until" value={to} required={false} onChange={setTo} />
      </div>
      <PagedList pages={pages} empty="Nothing was found.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Activity, newest first</caption>
              <thead>
                <tr>
                  <th scope="col">When</th>
                  <th scope="col">Who</th>
                  <th scope="col">Action</th>
                  <th scope="col">Result</th>
                  <th scope="col">Concerned</th>
                </tr>
              </thead>
              <tbody>
                {items.map((e) => (
                  <tr key={e.seq}>
                    <td>{new Date(e.occurredAt).toLocaleString()}</td>
                    <td>{e.actor ?? (e.actorUserId ? "Somebody without access" : "The platform")}</td>
                    <th scope="row">{actionLabel(e.action)}</th>
                    <td>{label(e.outcome)}</td>
                    <td>
                      {e.subjectType && label(e.subjectType)}
                      {e.subjectId && <p className="code">{e.subjectId}</p>}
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

function PersonFilter({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const people = useAll<Schemas["TenantMember"]>("/memberships");
  // Somebody who was invited again appears once.
  const emails = new Map(people.status === "ready" ? people.data.map((m) => [m.userId, m.email]) : []);
  return (
    <SelectField
      label="Person"
      value={value}
      empty="Everybody"
      options={[...emails].map(([id, email]) => ({ value: id, text: email }))}
      onChange={onChange}
    />
  );
}
