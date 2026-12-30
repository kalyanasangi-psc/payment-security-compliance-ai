import { useState } from "react";
import { Link, useParams } from "react-router";
import { patch, type ApiError, type Schemas } from "../api/client";
import { asApiError, useLoad, useSubmit } from "../api/hooks";
import { label } from "../ui/labels";
import { Choices, Failure, Load, ScreenTitle, TextArea } from "../ui/parts";
import { StartTest } from "../ui/TestRuns";
import { Overdue } from "./Gaps";
import { encodeId } from "./ids";
import { MeasureForm, type Plan } from "./MeasureForm";
import { shown } from "./Requests";

type Detail = Schemas["RemediationDetail"];

/** One measure: what is wrong, what to do, the proof and the history. */
export function Measure() {
  const { remediationId } = useParams();
  const path = `/remediations/${encodeId(remediationId)}`;
  const detail = useLoad<Detail>(path);
  const [done, setDone] = useState("");
  const saved = (text: string) => {
    setDone(text);
    if (detail.status === "ready") detail.reload();
  };
  if (detail.status === "failed") {
    return (
      <>
        <ScreenTitle>Measure</ScreenTitle>
        <Failure error={detail.error} retry={detail.reload} />
      </>
    );
  }
  return (
    <Load of={detail}>
      {(d) => {
        const m = d.remediation;
        return (
          <>
            <ScreenTitle>{`Measure for ${m.requirementId}`}</ScreenTitle>
            <p role="status">{done}</p>
            {m.versionClosed && (
              <p className="warning">This measure belongs to a closed version of the assessment and stays as it is.</p>
            )}
            <dl>
              <dt>Requirement</dt>
              <dd>
                <Link to={`../requirements/${encodeId(m.requirementId)}`}>{m.requirementId}</Link> {m.title}
              </dd>
              <dt>Gap when it was planned</dt>
              <dd>{label(m.gapClass)}</dd>
              <dt>State</dt>
              <dd>{label(m.status)}</dd>
              <dt>What is to be done</dt>
              <dd className="written">{m.recommendation}</dd>
              <dt>What can happen</dt>
              <dd className="written">{m.securityImpact}</dd>
              <dt>Affected components</dt>
              <dd>{m.affectedComponents.join(", ")}</dd>
              <dt>Priority</dt>
              <dd>{label(m.priority)}</dd>
              <dt>Responsible</dt>
              <dd>{m.ownedByMe ? "You" : (m.owner ?? "Somebody who is no longer known")}</dd>
              <dt>Due</dt>
              <dd>
                {shown(m.dueDate)}
                {m.overdue && <Overdue />}
              </dd>
              <dt>Test again</dt>
              <dd>{m.retestRequired ? "Yes" : "No"}</dd>
              <dt>Opened</dt>
              <dd>
                {new Date(m.openedAt).toLocaleString()}
                {m.carriedOver && <p className="hint">Taken over from an earlier version of the assessment</p>}
              </dd>
            </dl>
            <Change key={`change ${m.etag}`} detail={d} path={path} saved={saved} />
            <Proof detail={d} />
            <TestsAgain
              detail={d}
              started={() => {
                saved("The test was started. Its result appears under Tests.");
              }}
            />
            <Report key={`report ${m.etag}`} detail={d} path={path} saved={saved} />
            <History detail={d} />
          </>
        );
      }}
    </Load>
  );
}

function Change({ detail, path, saved }: { detail: Detail; path: string; saved: (text: string) => void }) {
  const m = detail.remediation;
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  if (!m.mayChange) return null;
  const send = async (changes: object, text: string) => {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    try {
      await patch(path, changes, m.etag);
      saved(text);
    } catch (failure) {
      setBusy(false);
      setError(asApiError(failure));
    }
  };
  const before: Plan = {
    recommendation: m.recommendation,
    securityImpact: m.securityImpact,
    priority: m.priority,
    affectedComponents: m.affectedComponents,
    ownerUserId: m.ownerUserId,
    dueDate: m.dueDate,
    retestRequired: m.retestRequired,
  };
  if (open) {
    return (
      <MeasureForm
        assessmentId={encodeId(m.assessmentId)}
        title="Change the measure"
        button="Save the changes"
        plan={before}
        busy={busy}
        error={error}
        cancel={() => {
          setOpen(false);
          setError(undefined);
        }}
        send={(plan) => {
          const changes = Object.fromEntries(
            Object.entries(plan).filter(
              ([name, value]) => JSON.stringify(value) !== JSON.stringify(before[name as keyof Plan]),
            ),
          );
          if (Object.keys(changes).length === 0) setOpen(false);
          else void send(changes, "Your changes were saved.");
        }}
      />
    );
  }
  const status = (to: string, text: string, said: string) => (
    <button type="button" aria-disabled={busy} onClick={() => void send({ status: to }, said)}>
      {text}
    </button>
  );
  return (
    <>
      {error && <Failure error={error} />}
      <p>
        {m.status === "closure_submitted" ? (
          status("in_progress", "Take the report back", "The report was taken back. Nobody has to decide it any more.")
        ) : (
          <>
            {m.status === "open" && status("in_progress", "Work has started", "The measure is in progress.")}{" "}
            <button
              type="button"
              onClick={() => {
                setOpen(true);
              }}
            >
              Change the measure…
            </button>
          </>
        )}
      </p>
    </>
  );
}

function Proof({ detail: d }: { detail: Detail }) {
  const m = d.remediation;
  return (
    <>
      <h2>Proof</h2>
      {d.expectedEvidence.length > 0 && (
        <>
          <p>The compliance pack asks for:</p>
          <ul>
            {d.expectedEvidence.map((e) => (
              <li key={e.definitionId}>{e.title}</li>
            ))}
          </ul>
        </>
      )}
      {d.retestProcedures.length > 0 && <p>Test again with: {d.retestProcedures.join(", ")}</p>}
      {d.needsSystemEvidence && (
        <p className="warning">
          The compliance pack asks for evidence straight from a system, which the platform cannot collect yet. The repair
          can be reported, but uploaded files are not enough to accept it.
        </p>
      )}
      {d.proof.length === 0 ? (
        <p>Nothing has been handed in since the measure was opened.</p>
      ) : (
        <ul>
          {d.proof.map((p) => (
            <li key={p.evidenceId}>
              {p.fileName}{" "}
              <span className="hint">
                {new Date(p.receivedAt).toLocaleString()},{" "}
                {p.read ? "an assessor recorded what it shows" : "nobody has recorded yet what it shows"}
                {p.named && ", named in the last report"}
              </span>
            </li>
          ))}
        </ul>
      )}
      {m.mayReport && (
        <p>
          <Link to={`../evidence/new?requirement=${encodeURIComponent(m.requirementId)}`}>Upload proof</Link>
        </p>
      )}
    </>
  );
}

function TestsAgain({ detail: d, started }: { detail: Detail; started: () => void }) {
  if (d.testsAgain.length === 0) return null;
  return (
    <>
      <h2>Tests</h2>
      <p>The repair is accepted only if each of these tests was done again and its result is named as proof.</p>
      <ul className="entries">
        {d.testsAgain.map((t) => (
          <li key={t.testId}>
            <p>
              <strong>{t.objective}</strong>
            </p>
            <p>
              {!t.done
                ? "Not done since the measure was opened."
                : t.named
                  ? "Done again, and named in the last report."
                  : "Done again, but not named as proof yet."}
            </p>
            {!t.done && t.testPlanId === null && !d.remediation.versionClosed && (
              <p className="hint">
                It needs a permitted plan first: <Link to="../tests">see the tests</Link>.
              </p>
            )}
            {t.testPlanId !== null && d.remediation.status !== "closed" && !d.remediation.versionClosed && (
              <StartTest planId={t.testPlanId} testId={t.testId} text="Test again" started={started} />
            )}
          </li>
        ))}
      </ul>
    </>
  );
}

function Report({ detail, path, saved }: { detail: Detail; path: string; saved: (text: string) => void }) {
  const m = detail.remediation;
  const [chosen, setChosen] = useState<string[]>([]);
  const [comment, setComment] = useState("");
  const { submit, busy, error } = useSubmit(
    `${path}/closure`,
    () => {
      saved("Reported. Somebody who had no part in it decides under Reviews.");
    },
    { etag: m.etag },
  );
  if (m.status === "closure_submitted") {
    return <p>The repair was reported. Somebody who had no part in it decides under Reviews.</p>;
  }
  if (!m.mayReport || detail.proof.length === 0) return null;
  return (
    <form
      className="panel"
      aria-label="Report as done"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || chosen.length === 0) return;
        void submit({ closureEvidenceIds: chosen, ...(comment.trim() !== "" && { comment: comment.trim() }) });
      }}
    >
      <h2>Report as done</h2>
      <Choices
        legend="Evidence that proves the repair"
        options={detail.proof.map((p) => ({ value: p.evidenceId, text: p.fileName }))}
        chosen={chosen}
        onChange={setChosen}
      />
      <TextArea label="Comment" required={false} value={comment} onChange={setComment} />
      {chosen.length === 0 && <p className="hint">Choose at least one file.</p>}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy || chosen.length === 0}>
        Report as done
      </button>
    </form>
  );
}

const KINDS: Record<Detail["history"][number]["kind"], string> = {
  created: "Planned",
  carried_over: "Taken over into this version",
  changed: "Changed",
  submitted: "Reported as done",
  accepted: "Repair accepted",
  rejected: "Repair not accepted",
};
const NAMES: Record<string, string> = {
  owner: "Responsible",
  dueDate: "Due",
  priority: "Priority",
  status: "State",
  retestRequired: "Test again",
  recommendation: "What is to be done",
  securityImpact: "What can happen",
  affectedComponents: "Affected components",
};

function change(name: string, value: string): string {
  const text =
    name === "dueDate" ? shown(value) : name === "retestRequired" ? (value === "true" ? "Yes" : "No") : name === "owner" ? value : label(value);
  return `${NAMES[name] ?? name}: ${text}`;
}

function History({ detail }: { detail: Detail }) {
  return (
    <>
      <h2>History</h2>
      <ul className="entries">
        {detail.history.map((h) => (
          <li key={`${h.at} ${h.kind}`}>
            <p>
              <strong>{KINDS[h.kind]}</strong>
            </p>
            {h.kind === "changed" &&
              Object.entries(h.changes).map(([name, value]) => <p key={name}>{change(name, value)}</p>)}
            {h.comment !== null && <p className="written">{h.comment}</p>}
            <p className="hint">
              {h.by ?? "Somebody who is no longer known"}, {new Date(h.at).toLocaleString()}
            </p>
          </li>
        ))}
      </ul>
    </>
  );
}
