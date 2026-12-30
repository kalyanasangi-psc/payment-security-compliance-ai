import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Choices, Failure, Load, ScreenTitle, TextArea } from "../ui/parts";
import { encodeId } from "./ids";

type Linked = Schemas["LinkedAssessments"];
type One = Linked["current"];
type Shared = Schemas["SharedEvidence"];

/** The standards of one product and environment side by side. There is no combined result. */
export function Standards() {
  const id = encodeId(useParams().assessmentId);
  // Whoever has access to single assessments sees nothing of the others.
  return may(useMembership(), "listLinkedAssessments") ? (
    <SideBySide id={id} />
  ) : (
    <>
      <ScreenTitle>Evidence shared with this assessment</ScreenTitle>
      <SharedEvidence id={id} />
    </>
  );
}

function SideBySide({ id }: { id: string }) {
  const membership = useMembership();
  const links = useLoad<Linked>(`/assessments/${id}/links`);
  return (
    <>
      <ScreenTitle>Standards</ScreenTitle>
      <p>
        Each standard has its own assessment, result and report. What holds for one says nothing about the other, so
        there is no combined score.
      </p>
      <Load of={links}>
        {(l) => {
          const linked = l.items.filter((a) => a.linked);
          return (
            <>
              <p>
                <strong>Internal readiness, not an official score.</strong> These numbers are not a certification.
              </p>
              <Table items={[l.current, ...linked]} current={l.current.assessmentId} />
              {may(membership, "linkAssessments") && (
                <Links id={id} items={l.items} changed={links.reload} />
              )}
              {l.sampleControls === null && (
                <p>There is no approved control library, so evidence cannot be offered to another standard.</p>
              )}
              {l.sampleControls === true && (
                <p className="warning">
                  The control library is an invented sample. It shows how evidence is shared, not that real standards
                  have these requirements in common.
                </p>
              )}
            </>
          );
        }}
      </Load>
      {may(membership, "listSharedEvidence") && <SharedEvidence id={id} />}
    </>
  );
}

function Table({ items, current }: { items: One[]; current: string }) {
  return (
    <div className="scroll">
      <table>
        <caption className="visually-hidden">Assessments of this product and environment by standard</caption>
        <thead>
          <tr>
            <th scope="col">Standard</th>
            <th scope="col">Assessment</th>
            <th scope="col">State</th>
            <th scope="col">Satisfied</th>
            <th scope="col">Not satisfied</th>
            <th scope="col">Open</th>
            <th scope="col">Not applicable</th>
            <th scope="col">Requirements</th>
          </tr>
        </thead>
        <tbody>
          {items.map((a) => (
            <tr key={a.assessmentId}>
              <th scope="row">
                {a.packId} {a.packVersion}
              </th>
              <td>
                {a.assessmentId === current ? (
                  `${a.name} (this one)`
                ) : (
                  <Link to={`../../${encodeId(a.assessmentId)}`} relative="path">
                    {a.name}
                  </Link>
                )}
              </td>
              <td>{label(a.lifecycleState)}</td>
              <td>{a.satisfied}</td>
              <td>{a.notSatisfied}</td>
              <td>{a.open}</td>
              <td>{a.notApplicable}</td>
              <td>{a.total}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function Links({ id, items, changed }: { id: string; items: One[]; changed: () => void }) {
  return items.length === 0 ? (
    <p>There is no assessment of another standard for this product and environment.</p>
  ) : (
    <>
      <h2>Links</h2>
      <p>Between linked assessments, evidence can be requested once and offered to the other.</p>
      <ul className="entries">
        {items.map((a) => (
          <li key={`${a.assessmentId} ${String(a.linked)}`}>
            {a.linked ? <Unlink id={id} other={a} changed={changed} /> : <NewLink id={id} other={a} changed={changed} />}
          </li>
        ))}
      </ul>
    </>
  );
}

function NewLink({ id, other, changed }: { id: string; other: One; changed: () => void }) {
  const { submit, busy, error } = useSubmit(`/assessments/${id}/links`, changed);
  return (
    <>
      <p>
        {other.name} ({other.packId}){" "}
        <button
          type="button"
          aria-disabled={busy}
          aria-label={`Link ${other.name}`}
          onClick={() => {
            if (!busy) void submit({ assessmentId: other.assessmentId });
          }}
        >
          Link
        </button>
      </p>
      {error && <Failure error={error} />}
    </>
  );
}

function Unlink({ id, other, changed }: { id: string; other: One; changed: () => void }) {
  const { submit, busy, error } = useSubmit(`/assessments/${id}/links/${encodeId(other.assessmentId)}`, changed, {
    remove: true,
  });
  return (
    <>
      <p>
        {other.name} ({other.packId}), linked{" "}
        <button
          type="button"
          aria-disabled={busy}
          aria-label={`End the link with ${other.name}`}
          onClick={() => {
            if (!busy) void submit({});
          }}
        >
          End the link
        </button>
      </p>
      <p className="hint">What was accepted before stays. Nothing new can be offered.</p>
      {error && <Failure error={error} />}
    </>
  );
}

function SharedEvidence({ id }: { id: string }) {
  const shared = useLoad<Schemas["SharedEvidenceList"]>(`/assessments/${id}/shared-evidence`);
  return (
    <>
      <h2>Shared evidence</h2>
      <Load of={shared}>
        {({ items }) =>
          items.length === 0 ? (
            <p>No evidence has been offered here or from here.</p>
          ) : (
            <ul className="entries">
              {items.map((s) => (
                <Offer key={`${s.sharedEvidenceId} ${s.etag}`} offer={s} changed={shared.reload} />
              ))}
            </ul>
          )
        }
      </Load>
    </>
  );
}

/** Whoever sees only this assessment is not told which standard the file comes from. */
function offered(from: string | null): string {
  return from === null ? "offered from another assessment" : `offered from ${from}`;
}

function state(s: Shared): string {
  switch (s.status) {
    case "offered":
      return s.current
        ? "Waits for the check of an assessor. It does not count yet."
        : "There is a newer version of the file, so this offer cannot be accepted.";
    case "accepted":
      return "Accepted for this standard. Its own questions still have to be answered.";
    case "refused":
      return `Refused: ${s.comment ?? ""}`;
    case "withdrawn":
      return `Withdrawn: ${s.withdrawalReason ?? ""}`;
  }
}

function Offer({ offer, changed }: { offer: Shared; changed: () => void }) {
  const membership = useMembership();
  const name = offer.fileName ?? "File";
  return (
    <li>
      <p>
        <strong>{name}</strong>, {offer.incoming ? offered(offer.sourcePackId) : `offered to ${offer.targetPackId}`}
        : {offer.title ?? offer.definitionId}
      </p>
      <p>{state(offer)}</p>
      <p className="hint">
        For {offer.requirementIds.join(", ")}; common control: {offer.controls.join(", ")}. {label(offer.trustLevel)},{" "}
        {new Date(offer.acceptedAt).toLocaleDateString()}
      </p>
      {offer.incoming && (
        <p>
          <Link to={`../evidence/${encodeId(offer.evidenceId)}?page=1`}>Read {name}</Link>
        </p>
      )}
      {offer.incoming && offer.status === "accepted" && offer.current && (
        <p>
          Answer the questions for{" "}
          {offer.requirementIds.map((r, i) => (
            <span key={r}>
              {i > 0 && ", "}
              <Link to={`../requirements/${encodeId(r)}/evidence/${encodeId(offer.evidenceId)}`}>{r}</Link>
            </span>
          ))}
        </p>
      )}
      {offer.incoming && offer.status === "offered" && may(membership, "decideSharedEvidence") && (
        offer.mayDecide ? (
          <Check offer={offer} name={name} changed={changed} />
        ) : (
          <p className="hint">You offered or contributed it, so somebody else has to check it.</p>
        )
      )}
      {(offer.status === "offered" || offer.status === "accepted") && may(membership, "withdrawSharedEvidence") && (
        <Withdraw offer={offer} name={name} changed={changed} />
      )}
    </li>
  );
}

const FITS = [
  { value: "scopeFits", text: "It is about the systems that are in scope here" },
  { value: "ageFits", text: "It is recent enough for this standard" },
  { value: "methodFits", text: "It was obtained in a way this standard accepts" },
  { value: "coverageFits", text: "It covers what these requirements ask for" },
];

/** An assessor checks the evidence for this standard; what another standard made of it does not count. */
function Check({ offer, name, changed }: { offer: Shared; name: string; changed: () => void }) {
  const [open, setOpen] = useState(false);
  const [fits, setFits] = useState<string[]>([]);
  const [comment, setComment] = useState("");
  const { submit, busy, error } = useSubmit(`/shared-evidence/${encodeId(offer.sharedEvidenceId)}/decision`, changed, {
    etag: offer.etag,
  });
  if (!open) {
    return (
      <button
        type="button"
        aria-label={`Check ${name} for this standard`}
        onClick={() => {
          setOpen(true);
        }}
      >
        Check for this standard…
      </button>
    );
  }
  const all = fits.length === FITS.length;
  return (
    <form
      className="panel"
      aria-label={`Check ${name}`}
      onSubmit={(e) => {
        e.preventDefault();
        if (busy) return;
        void submit({
          accept: all,
          ...Object.fromEntries(FITS.map((f) => [f.value, fits.includes(f.value)])),
          ...(comment.trim() !== "" && { comment: comment.trim() }),
        });
      }}
    >
      <Choices legend="What fits for this standard" options={FITS} chosen={fits} onChange={setFits} />
      <TextArea label={all ? "Comment (optional)" : "What does not fit"} value={comment} required={!all} onChange={setComment} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        {all ? "Accept for this standard" : "Refuse"}
      </button>
    </form>
  );
}

function Withdraw({ offer, name, changed }: { offer: Shared; name: string; changed: () => void }) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const { submit, busy, error } = useSubmit(
    `/shared-evidence/${encodeId(offer.sharedEvidenceId)}/withdrawal`,
    changed,
    { etag: offer.etag },
  );
  if (!open) {
    return (
      <button
        type="button"
        aria-label={`Withdraw ${name}`}
        onClick={() => {
          setOpen(true);
        }}
      >
        Withdraw…
      </button>
    );
  }
  return (
    <form
      className="panel"
      aria-label={`Withdraw ${name}`}
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ reason: reason.trim() });
      }}
    >
      {offer.status === "accepted" && (
        <p>What relies on it in an open assessment has to be judged again. A closed one keeps its result and shows a hint.</p>
      )}
      <TextArea label="Why it is withdrawn" value={reason} onChange={setReason} />
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Withdraw
      </button>
    </form>
  );
}
