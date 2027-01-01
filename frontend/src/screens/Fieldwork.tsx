import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, usePages, useSubmit } from "../api/hooks";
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
  const [message, setMessage] = useState("");
  return (
    <>
      <ScreenTitle>Interviews and observations</ScreenTitle>
      <p>
        What assessors asked and watched for the testing procedures of the evidence plan. A record changes no result and
        is never deleted. Its author can correct or withdraw it.
      </p>
      <PagedList pages={pages} empty="No interview or observation has been recorded.">
        {(items) => (
          <List
            items={items}
            onCorrect={records ? setCorrected : undefined}
            onWithdrawn={() => {
              setCorrected(undefined);
              setMessage("The record is withdrawn.");
              pages.first.reload();
            }}
          />
        )}
      </PagedList>
      <p role="status">{message}</p>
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
            setMessage("The record is saved.");
            pages.first.reload();
          }}
        />
      )}
    </>
  );
}

type ListProps = { items: Item[]; onCorrect: ((item: Item) => void) | undefined; onWithdrawn: () => void };

function List({ items, onCorrect, onWithdrawn }: ListProps) {
  return (
    <ul className="entries" aria-label="Records, newest first">
      {items.map((f) => (
        <li key={f.fieldworkId}>
          <p>
            <strong>{label(f.method)}</strong> on {shown(f.heldOn)}: {f.role}
            {f.replacedBy !== null && " (replaced by a correction, does not count)"}
            {f.withdrawnAt !== null && " (withdrawn, does not count)"}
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
          {f.withdrawalReason !== null && <p className="written">Why it was withdrawn: {f.withdrawalReason}</p>}
          <p className="hint">
            {f.mine ? "You" : (f.recordedBy ?? "Somebody who is no longer known")}, {new Date(f.createdAt).toLocaleString()}
          </p>
          {onCorrect && f.mine && f.replacedBy === null && f.withdrawnAt === null && (
            <>
              <button
                type="button"
                aria-label={`Correct the ${f.method} of ${shown(f.heldOn)}: ${f.role}`}
                onClick={() => {
                  onCorrect(f);
                }}
              >
                Correct
              </button>{" "}
              <Withdraw item={f} done={onWithdrawn} />
            </>
          )}
        </li>
      ))}
    </ul>
  );
}

function Withdraw({ item, done }: { item: Item; done: () => void }) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  const { submit, busy, error } = useSubmit(`/fieldwork/${encodeId(item.fieldworkId)}/withdrawal`, done);
  const name = `the ${item.method} of ${shown(item.heldOn)}: ${item.role}`;
  if (!open) {
    return (
      <button
        type="button"
        aria-label={`Withdraw ${name}`}
        onClick={() => {
          setOpen(true);
        }}
      >
        Withdraw
      </button>
    );
  }
  return (
    <form
      aria-label={`Withdraw ${name}`}
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ reason: reason.trim() });
      }}
    >
      <p className="hint">The record stays in the list with your reason and no longer counts. This cannot be undone.</p>
      <TextArea label="Why it is withdrawn" value={reason} maxLength={1000} onChange={setReason} />
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Withdraw the record
      </button>{" "}
      <button
        type="button"
        onClick={() => {
          setOpen(false);
        }}
      >
        Keep it
      </button>
    </form>
  );
}

type NewProps = { assessmentId: string; corrects: Item | undefined; cancel: () => void; done: () => void };

function NewRecord(props: NewProps) {
  // The plan is not open to members limited to single assessments; the requirements are.
  return useMembership().singleAssessments ? <FromRequirements {...props} /> : <FromPlan {...props} />;
}

function FromRequirements(props: NewProps) {
  const all = useAll<Schemas["requirementStatus"]>(`/assessments/${props.assessmentId}/requirements`);
  return (
    <Load of={all}>
      {(list) => (
        <Form
          {...props}
          requirements={list.filter((r) => r.applicability !== "not_applicable").map((r) => r.requirementId)}
        />
      )}
    </Load>
  );
}

function FromPlan(props: NewProps) {
  const plan = useAll<Entry>(`/assessments/${props.assessmentId}/evidence-plan?state=planned`);
  return (
    <Load of={plan}>
      {(entries) => {
        // An entry exists per kind of evidence, so a procedure can be there more than once.
        const planned = new Map<string, Procedure>();
        for (const e of entries) {
          if (e.procedureId !== null) {
            const p = { requirementId: e.requirementId, procedureId: e.procedureId };
            planned.set(keyOf(p), p);
          }
        }
        const procedures = [...planned.values()];
        return procedures.length > 0 ? (
          <Form {...props} requirements={[...new Set(procedures.map((p) => p.requirementId))]} planned={procedures} />
        ) : (
          <p className="hint">A record names testing procedures of the evidence plan. There are none yet.</p>
        );
      }}
    </Load>
  );
}

type OfferProps = { requirement: string; offered: Procedure[]; chosen: Procedure[]; choose: (all: Procedure[]) => void };

function Offer({ requirement, offered, chosen, choose }: OfferProps) {
  if (offered.length === 0) return <p className="hint">This requirement has no testing procedure.</p>;
  return (
    <Choices
      legend={`Testing procedures of ${requirement}`}
      options={offered.map((p) => ({ value: keyOf(p), text: p.procedureId }))}
      chosen={chosen.map(keyOf)}
      onChange={(keys) => {
        const others = chosen.filter((p) => p.requirementId !== requirement);
        choose([...others, ...offered.filter((p) => keys.includes(keyOf(p)))]);
      }}
    />
  );
}

function OfferOf({ assessmentId, ...props }: Omit<OfferProps, "offered"> & { assessmentId: string }) {
  const { requirement } = props;
  const detail = useLoad<Schemas["RequirementDetail"]>(`/assessments/${assessmentId}/requirements/${encodeId(requirement)}`);
  return (
    <Load of={detail}>
      {(d) => (
        <Offer {...props} offered={d.procedures.map((p) => ({ requirementId: requirement, procedureId: p.procedureId }))} />
      )}
    </Load>
  );
}

/** `planned` is undefined for whoever does not read the plan: Core then says if one is not in it. */
type FormProps = NewProps & { requirements: string[]; planned?: Procedure[] };

function Form({ assessmentId, corrects, cancel, done, requirements, planned }: FormProps) {
  const [method, setMethod] = useState<string>(corrects?.method ?? "");
  const [heldOn, setHeldOn] = useState(corrects?.heldOn ?? "");
  const [role, setRole] = useState(corrects?.role ?? "");
  const [summary, setSummary] = useState(corrects?.summary ?? "");
  const [requirement, setRequirement] = useState("");
  const [chosen, setChosen] = useState<Procedure[]>(corrects?.procedures ?? []);
  const { submit, busy, error } = useSubmit(`/assessments/${assessmentId}/fieldwork`, done);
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
      {requirement !== "" &&
        (planned ? (
          <Offer
            requirement={requirement}
            offered={planned.filter((p) => p.requirementId === requirement)}
            chosen={chosen}
            choose={setChosen}
          />
        ) : (
          <OfferOf assessmentId={assessmentId} requirement={requirement} chosen={chosen} choose={setChosen} />
        ))}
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
