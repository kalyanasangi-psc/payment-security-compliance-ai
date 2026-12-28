import { useEffect, useRef, useState } from "react";
import { Link, useParams } from "react-router";
import { patch, type ApiError, type Schemas } from "../api/client";
import { asApiError, useAll, usePages, type Loaded } from "../api/hooks";
import { canOwnRequests, may, useMembership } from "../session";
import { label } from "../ui/labels";
import { DateField, Failure, Load, PagedList, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Request = Schemas["EvidenceRequest"];
type Member = Schemas["TenantMember"];

/** Today where the person is, as the API writes dates. */
export function today(): string {
  const now = new Date();
  return new Date(now.getTime() - now.getTimezoneOffset() * 60_000).toISOString().slice(0, 10);
}

/** A date without a time belongs to no time zone. */
function shown(date: string): string {
  return new Date(`${date}T00:00:00Z`).toLocaleDateString(undefined, { timeZone: "UTC" });
}

function active(m: Member): boolean {
  return !m.validTo || Date.parse(m.validTo) > Date.now();
}

/** Core lists the members only to those who are responsible for the whole company. */
export function tooNarrow(members: Loaded<unknown>): boolean {
  return members.status === "failed" && members.error.status === 403;
}

export function ownersOf(members: Member[]): { value: string; text: string }[] {
  return members
    .filter((m) => active(m) && canOwnRequests(m.roles))
    .map((m) => ({ value: m.userId, text: `${m.email} (${m.roles.map(label).join(", ")})` }));
}

export function Requests() {
  const membership = useMembership();
  const id = encodeId(useParams().assessmentId);
  const pages = usePages<Request>(`/assessments/${id}/evidence-requests`);
  const manages = may(membership, "updateEvidenceRequest");
  return (
    <>
      <ScreenTitle>Evidence requests</ScreenTitle>
      <p>
        &ldquo;Collected&rdquo; means that nothing more is expected for a request. Whether the evidence is sufficient is
        decided in a review.
      </p>
      {may(membership, "createEvidenceRequest") && (
        <p>
          <Link className="button primary" to="new">
            Ask for evidence
          </Link>
        </p>
      )}
      <PagedList pages={pages} empty="No evidence has been requested.">
        {(items) =>
          manages ? (
            <WithNames items={items} changed={pages.first.status === "ready" ? pages.first.reload : undefined} />
          ) : (
            <Table items={items} owner={(r) => (r.ownedByMe ? "You" : "A colleague")} />
          )
        }
      </PagedList>
    </>
  );
}

function WithNames({ items, changed }: { items: Request[]; changed: (() => void) | undefined }) {
  const members = useAll<Member>("/memberships");
  const [open, setOpen] = useState<string>();
  const request = items.find((r) => r.evidenceRequestId === open);
  if (tooNarrow(members)) {
    return (
      <>
        <p>Names are shown, and requests changed, only by those who are responsible for the whole company.</p>
        <Table items={items} owner={(r) => (r.ownedByMe ? "You" : "A colleague")} />
      </>
    );
  }
  return (
    <Load of={members}>
      {(all) => (
        <>
          <Table
            items={items}
            owner={(r) => {
              const owner = all.find((m) => m.userId === r.ownerUserId);
              return owner && active(owner) ? owner.email : "No longer a member";
            }}
            onChange={setOpen}
          />
          {request && (
            <Change
              key={request.etag}
              request={request}
              members={all}
              done={() => {
                setOpen(undefined);
                changed?.();
              }}
            />
          )}
        </>
      )}
    </Load>
  );
}

function Table(props: { items: Request[]; owner: (r: Request) => string; onChange?: (id: string) => void }) {
  const mayUpload = may(useMembership(), "createUpload");
  const { onChange } = props;
  return (
    <div className="scroll">
      <table>
        <caption className="visually-hidden">Evidence requests by due date</caption>
        <thead>
          <tr>
            <th scope="col">Evidence</th>
            <th scope="col">Requirements</th>
            <th scope="col">Owner</th>
            <th scope="col">Due</th>
            <th scope="col">State</th>
            <th scope="col">Actions</th>
          </tr>
        </thead>
        <tbody>
          {props.items.map((r) => {
            const name = r.title ?? r.definitionId;
            const closed = r.status === "collected" || r.versionClosed;
            return (
              <tr key={r.evidenceRequestId}>
                <th scope="row">{name}</th>
                <td>{r.requirementIds.join(", ")}</td>
                <td>{props.owner(r)}</td>
                <td>
                  {shown(r.dueDate)}
                  {!closed && r.dueDate < today() && (
                    <p>
                      <strong>Overdue</strong>
                    </p>
                  )}
                </td>
                <td>
                  {label(r.status)}
                  {r.versionClosed && <p className="hint">Belongs to a closed version of the assessment</p>}
                  {r.blockedReason !== null && <p className="hint">{r.blockedReason}</p>}
                  <p className="hint">
                    {r.acceptedUploads === 1 ? "1 file passed the checks" : `${String(r.acceptedUploads)} files passed the checks`}
                  </p>
                </td>
                <td>
                  {mayUpload && !closed && (
                    <Link
                      to={`../evidence/new?request=${encodeURIComponent(r.evidenceRequestId)}`}
                      aria-label={`Upload for ${name}`}
                    >
                      Upload
                    </Link>
                  )}{" "}
                  {onChange && !r.versionClosed && (
                    <button
                      type="button"
                      aria-label={`Change ${name}`}
                      onClick={() => {
                        onChange(r.evidenceRequestId);
                      }}
                    >
                      Change
                    </button>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

const STATES = [
  { value: "requested", text: "Open" },
  { value: "blocked", text: "Blocked" },
  { value: "collected", text: "Collected" },
];

function Change({ request, members, done }: { request: Request; members: Member[]; done: () => void }) {
  const before = request.status === "partially_collected" ? "requested" : request.status;
  const [owner, setOwner] = useState(request.ownerUserId);
  const [due, setDue] = useState(request.dueDate);
  const [status, setStatus] = useState<string>(before);
  const [reason, setReason] = useState(request.blockedReason ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    heading.current?.focus(); // the keyboard continues in the form
  }, []);
  const save = async () => {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    try {
      await patch(
        `/evidence-requests/${encodeId(request.evidenceRequestId)}`,
        {
          ...(owner !== request.ownerUserId && { ownerUserId: owner }),
          ...(due !== request.dueDate && { dueDate: due }),
          ...(status !== before && { status }),
          ...(status === "blocked" && reason.trim() !== "" && { blockedReason: reason.trim() }),
        },
        request.etag,
      );
      done();
    } catch (failure) {
      setBusy(false);
      setError(asApiError(failure));
    }
  };
  const owners = ownersOf(members);
  // Someone who left or lost the role stays visible as the present owner until another is chosen.
  if (!owners.some((o) => o.value === request.ownerUserId)) {
    owners.unshift({ value: request.ownerUserId, text: "Present owner (can no longer upload)" });
  }
  return (
    <form
      className="panel"
      aria-labelledby="change-request"
      onSubmit={(e) => {
        e.preventDefault();
        void save();
      }}
    >
      <h2 id="change-request" tabIndex={-1} ref={heading}>
        Change: {request.title ?? request.definitionId}
      </h2>
      <SelectField label="Owner" value={owner} options={owners} onChange={setOwner} />
      <DateField label="Due date" value={due} onChange={setDue} />
      <SelectField label="State" value={status} options={STATES} onChange={setStatus} />
      {status === "blocked" && (
        <div className="field">
          <label htmlFor="blocked-reason">Why the evidence cannot be collected</label>
          <input
            id="blocked-reason"
            type="text"
            required
            maxLength={500}
            autoComplete="off"
            aria-describedby="blocked-hint"
            value={reason}
            onChange={(e) => {
              setReason(e.target.value);
            }}
          />
          <p id="blocked-hint" className="hint">
            No card numbers, PINs, passwords or keys.
          </p>
        </div>
      )}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save
      </button>{" "}
      <button type="button" onClick={done}>
        Cancel
      </button>
    </form>
  );
}
