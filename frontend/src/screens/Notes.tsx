import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { Failure, PagedList, ScreenTitle, SelectField, TextArea } from "../ui/parts";
import { encodeId } from "./ids";

type Note = Schemas["AssessorNotePage"]["items"][number];

const KINDS: Record<Note["kind"], string> = {
  comment: "Comment",
  evidence_needed: "Evidence is needed",
  observation: "Observation",
};

/** Every note of the assessment's current version. */
export function Notes() {
  const id = encodeId(useParams().assessmentId);
  const pages = usePages<Note>(`/assessments/${id}/assessor-notes`);
  return (
    <>
      <ScreenTitle>Notes</ScreenTitle>
      <p>
        Assessors and compliance managers write notes on a requirement. A note changes no result and cannot be removed.
      </p>
      <PagedList pages={pages} empty="There are no notes yet.">
        {(items) => (
          <List items={items} requirement={(r) => <Link to={`../requirements/${encodeId(r)}`}>{r}</Link>} />
        )}
      </PagedList>
    </>
  );
}

/** The notes on one requirement, and a new one. */
export function NotesOf(props: { assessmentId: string; requirementId: string }) {
  const path = `/assessments/${props.assessmentId}/assessor-notes`;
  const pages = usePages<Note>(`${path}?requirementId=${encodeId(props.requirementId)}`);
  const writes = may(useMembership(), "addAssessorNote");
  return (
    <section aria-labelledby="notes">
      <h2 id="notes">Notes</h2>
      <PagedList pages={pages} empty="There are no notes on this requirement.">
        {(items) => <List items={items} />}
      </PagedList>
      {writes && <NewNote path={path} requirementId={props.requirementId} done={pages.first.reload} />}
    </section>
  );
}

function List({ items, requirement }: { items: Note[]; requirement?: (id: string) => React.ReactNode }) {
  return (
    <ul className="entries" aria-label="Notes, newest first">
      {items.map((n) => (
        <li key={n.noteId}>
          <p>
            <strong>{KINDS[n.kind]}</strong>
            {requirement && <> on {requirement(n.requirementId)}</>}
          </p>
          <p className="written">{n.text}</p>
          <p className="hint">
            {n.mine ? "You" : (n.author ?? "Somebody who is no longer known")}, {new Date(n.createdAt).toLocaleString()}
          </p>
        </li>
      ))}
    </ul>
  );
}

function NewNote({ path, requirementId, done }: { path: string; requirementId: string; done: () => void }) {
  const membership = useMembership();
  const assesses = membership.roles.some((r) => r === "internal_assessor" || r === "external_assessor");
  const [kind, setKind] = useState(assesses ? "" : "comment");
  const [text, setText] = useState("");
  const [saved, setSaved] = useState(false);
  const { submit, busy, error } = useSubmit(path, () => {
    setText("");
    setSaved(true);
    done();
  });
  return (
    <form
      className="panel"
      aria-label="New note"
      onSubmit={(e) => {
        e.preventDefault();
        setSaved(false);
        if (!busy) void submit({ requirementId, kind, text: text.trim() });
      }}
    >
      {assesses && (
        <>
          <SelectField
            label="Kind of note"
            value={kind}
            options={Object.entries(KINDS).map(([value, name]) => ({ value, text: name }))}
            onChange={setKind}
          />
          {kind === "observation" && (
            <p className="hint">An observation is no finding: propose “Not satisfied” above to record a gap.</p>
          )}
          {kind === "evidence_needed" && <p className="hint">The compliance managers are told and ask for the evidence.</p>}
        </>
      )}
      <TextArea label="Note" value={text} onChange={setText} />
      <p role="status">{saved ? "The note is saved." : ""}</p>
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Add the note
      </button>
    </form>
  );
}
