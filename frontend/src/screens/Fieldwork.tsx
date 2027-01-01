import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Choices, DateField, Failure, Load, PagedList, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";
import { shown, today } from "./Requests";

type Item = Schemas["FieldworkPage"]["items"][number];
type Entry = Schemas["EvidencePlanEntry"];
type Procedure = Schemas["FieldworkProcedure"];

const keyOf = (p: Procedure) => `${p.requirementId} ${p.procedureId}`;
const WHAT = { interview: "Role of the person spoken to", observation: "What was watched" };
const METHODS = (["interview", "observation"] as const).map((value) => ({ value, text: label(value) }));

/** Interviews and observations of the current version. */
export function Fieldwork() {
  const id = encodeId(useParams().assessmentId);
  const path = `/assessments/${id}/fieldwork`;
  const pages = usePages<Item>(path);
  const records = may(useMembership(), "recordFieldwork");
  const [corrected, setCorrected] = useState<Item>();
  const [saved, setSaved] = useState(0);
  return (
    <>
      <ScreenTitle>Interviews and observations</ScreenTitle>
      <p>
        What assessors asked and watched for the testing procedures of the evidence plan. A record changes no result and
        cannot be removed; a correction takes its place.
      </p>
      <PagedList pages={pages} empty="No interview or observation has been recorded.">
        {(items) => <List items={items} onCorrect={records ? setCorrected : undefined} />}
      </PagedList>
      <p role="status">{saved > 0 ? "The record is saved." : ""}</p>
      {records && (
        <NewRecord
          key={`${corrected?.fieldworkId ?? "new"} ${String(saved)}`}
          assessmentId={id}
          corrects={corrected}
          cancel={() => {
            setCorrected(undefined);
          }}
          done={() => {
            setCorrected(undefined);
            setSaved((n) => n + 1);
            pages.first.reload();
          }}
        />
      )}
    </>
  );
}

function List({ items, onCorrect }: { items: Item[]; onCorrect?: ((item: Item) => void) | undefined }) {
  return (
    <ul className="entries" aria-label="Records, newest first">
      {items.map((f) => (
        <li key={f.fieldworkId}>
          <p>
            <strong>{label(f.method)}</strong> on {shown(f.heldOn)}: {f.role}
            {f.replacedBy !== null && " (replaced by a correction, does not count)"}
          </p>
          <p>
            For{" "}
            {f.procedures.map((p, i) => (
              <span key={keyOf(p)}>
                {i > 0 && ", "}
                <Link to={`../requirements/${encodeId(p.requirementId)}`}>{p.requirementId}</Link> ({p.procedureId})
              </span>
            ))}
          </p>
          <p className="written">{f.summary}</p>
          <p className="hint">
            {f.mine ? "You" : (f.recordedBy ?? "Somebody who is no longer known")}, {new Date(f.createdAt).toLocaleString()}
          </p>
          {onCorrect && f.replacedBy === null && (
            <button
              type="button"
              aria-label={`Correct the ${f.method} of ${shown(f.heldOn)}: ${f.role}`}
              onClick={() => {
                onCorrect(f);
              }}
            >
              Correct
            </button>
          )}
        </li>
      ))}
    </ul>
  );
}

type NewProps = { assessmentId: string; corrects: Item | undefined; cancel: () => void; done: () => void };

function NewRecord(props: NewProps) {
  const plan = useAll<Entry>(`/assessments/${props.assessmentId}/evidence-plan?state=planned`);
  return (
    <Load of={plan}>
      {(entries) =>
        entries.some((e) => e.procedureId !== null) ? (
          <Form {...props} entries={entries} />
        ) : (
          <p className="hint">A record names testing procedures of the evidence plan. There are none yet.</p>
        )
      }
    </Load>
  );
}

function Form({ assessmentId, corrects, cancel, done, entries }: NewProps & { entries: Entry[] }) {
  const [method, setMethod] = useState<string>(corrects?.method ?? "");
  const [heldOn, setHeldOn] = useState(corrects?.heldOn ?? "");
  const [role, setRole] = useState(corrects?.role ?? "");
  const [summary, setSummary] = useState(corrects?.summary ?? "");
  const [requirement, setRequirement] = useState("");
  const [chosen, setChosen] = useState<Procedure[]>(corrects?.procedures ?? []);
  const { submit, busy, error } = useSubmit(`/assessments/${assessmentId}/fieldwork`, done);
  // An entry exists per kind of evidence, so a procedure can be there more than once.
  const procedures = new Map<string, Procedure>();
  for (const e of entries) {
    if (e.procedureId !== null) {
      const p = { requirementId: e.requirementId, procedureId: e.procedureId };
      procedures.set(keyOf(p), p);
    }
  }
  const requirements = [...new Set([...procedures.values()].map((p) => p.requirementId))];
  const offered = [...procedures.values()].filter((p) => p.requirementId === requirement);
  return (
    <form
      className="panel"
      aria-labelledby="new-record"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || chosen.length === 0) return;
        void submit({
          method, heldOn, role: role.trim(), summary: summary.trim(), procedures: chosen,
          ...(corrects && { replaces: corrects.fieldworkId }),
        });
      }}
    >
      <h2 id="new-record">{corrects ? "Correct a record" : "Record an interview or observation"}</h2>
      {corrects ? (
        <p>{label(corrects.method)}</p>
      ) : (
        <SelectField label="What it was" value={method} options={METHODS} onChange={setMethod} />
      )}
      <DateField label="Date" value={heldOn} max={today()} onChange={setHeldOn} />
      <TextField
        label={WHAT[method === "observation" ? "observation" : "interview"]}
        value={role}
        maxLength={100}
        hint="No names of people."
        onChange={setRole}
      />
      <TextArea label="What was said or seen" value={summary} maxLength={4000} onChange={setSummary} />
      <SelectField
        label="Requirement"
        value={requirement}
        options={requirements.map((r) => ({ value: r, text: r }))}
        empty="Choose to see its procedures"
        onChange={setRequirement}
      />
      {offered.length > 0 && (
        <Choices
          legend={`Testing procedures of ${requirement}`}
          options={offered.map((p) => ({ value: keyOf(p), text: p.procedureId }))}
          chosen={chosen.map(keyOf)}
          onChange={(keys) => {
            const others = chosen.filter((p) => p.requirementId !== requirement);
            setChosen([...others, ...offered.filter((p) => keys.includes(keyOf(p)))]);
          }}
        />
      )}
      <p>
        {chosen.length === 0
          ? "Choose at least one testing procedure."
          : `Chosen: ${chosen.map((p) => `${p.requirementId} (${p.procedureId})`).join(", ")}`}
      </p>
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy || chosen.length === 0}>
        Save the record
      </button>{" "}
      {corrects && (
        <button type="button" onClick={cancel}>
          Cancel
        </button>
      )}
    </form>
  );
}
