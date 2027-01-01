import { useEffect, useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, PagedList, ScreenTitle, SelectField, TextField } from "../ui/parts";
import { encodeId } from "./ids";
import { ownerOptions, useOwners } from "./Requests";

type Entry = Schemas["EvidencePlanEntry"];
type Owner = Schemas["EvidenceRequestOwnerList"]["items"][number];

const STATES = [
  { value: "planned", text: "Planned" },
  { value: "cancelled", text: "Cancelled" },
];

/** The seven ways of collecting evidence (FR-EVP-02). */
const WAYS: Record<Entry["methods"][number], string> = {
  automatic: "Read by the platform",
  manual_upload: "Uploaded file",
  prepared_from_verified_information: "Prepared from confirmed information",
  interview: "Interview",
  observation: "Observation",
  specialist_testing: "Test by a specialist",
  laboratory_evaluation: "Evaluation by a laboratory",
};

/** A procedure can need several kinds of evidence, so the kind belongs to the name. */
const nameOf = (e: Entry) =>
  [e.requirementId, e.procedureId !== null && `procedure ${e.procedureId}`, e.definitionId].filter(Boolean).join(", ");

/** What has to be collected for which requirement and testing procedure, made from the compliance pack. */
export function EvidencePlan() {
  const id = encodeId(useParams().assessmentId);
  const membership = useMembership();
  const [state, setState] = useState("planned");
  const pages = usePages<Entry>(`/assessments/${id}/evidence-plan${state === "" ? "" : `?state=${state}`}`);
  const first = pages.first.status === "ready" ? (pages.first.data as Schemas["EvidencePlanPage"]) : undefined;
  return (
    <>
      <ScreenTitle>Evidence plan</ScreenTitle>
      <p>
        The platform makes this plan from the compliance pack when the planning begins. What neither the pack nor a
        person says is shown as “Unknown”. A plan is no evidence.
      </p>
      <SelectField label="Show" value={state} options={STATES} empty="All entries" onChange={setState} />
      <PagedList
        pages={pages}
        empty={first?.planned === false ? "The plan is made when the assessment moves to “Planning”." : "There are no such entries."}
      >
        {(items) =>
          may(membership, "assignEvidencePlanEntry") ? (
            <Assignable items={items} changed={pages.first.reload} />
          ) : (
            <Table items={items} owner={(e) => (e.ownerUserId === null ? null : "Named")} />
          )
        }
      </PagedList>
    </>
  );
}

function Assignable({ items, changed }: { items: Entry[]; changed: () => void }) {
  const owners = useOwners(encodeId(useParams().assessmentId));
  const [open, setOpen] = useState<string>();
  const entry = items.find((e) => e.evidencePlanEntryId === open);
  return (
    <Load of={owners}>
      {({ items: all }) => (
        <>
          {entry && (
            <Assign
              key={entry.etag}
              entry={entry}
              owners={all}
              done={(saved) => {
                setOpen(undefined);
                if (saved) changed();
              }}
            />
          )}
          <Table
            items={items}
            owner={(e) =>
              e.ownerUserId === null
                ? null
                : (all.find((o) => o.userId === e.ownerUserId)?.email ?? "Somebody who can no longer upload")
            }
            onAssign={setOpen}
          />
        </>
      )}
    </Load>
  );
}

/** One attribute; nothing known is said, not left empty. */
function Fact({ name, children }: { name: string; children: string | null }) {
  return (
    <div className="pair">
      <dt>{name}</dt>
      <dd>{children === null || children === "" ? <em>Unknown</em> : children}</dd>
    </div>
  );
}

const list = (codes: string[]) => codes.map(label).join(", ");

function Table(props: { items: Entry[]; owner: (e: Entry) => string | null; onAssign?: (id: string) => void }) {
  return (
    <ul className="entries" aria-label="Entries of the plan">
      {props.items.map((e) => (
        <li key={e.evidencePlanEntryId}>
          <p>
            <strong>
              <Link to={`../requirements/${encodeId(e.requirementId)}`}>{e.requirementId}</Link>
              {e.procedureId !== null && `, procedure ${e.procedureId}`}
            </strong>
            {e.state === "cancelled" && " (cancelled: does not apply)"}
          </p>
          <p>
            {e.evidenceType === null ? <em>Kind of evidence unknown</em> : label(e.evidenceType)}
            {e.definitionId !== null && ` (${e.definitionId})`}. Owner:{" "}
            {props.owner(e) ?? <em>Unknown</em>}
          </p>
          <details>
            <summary>
              All attributes
              {e.unknown.length > 0 && ` (${String(e.unknown.length)} unknown)`}
            </summary>
            <dl>
              <Fact name="Standard">{e.standard}</Fact>
              <Fact name="Testing procedure">{e.procedureId}</Fact>
              <Fact name="Source">{list(e.sources)}</Fact>
              <Fact name="Component">
                {e.targetComponent ?? (!e.unknown.includes("target_component") ? "None named; the pack names the kinds" : null)}
              </Fact>
              <Fact name="Kinds of components the pack names">{list(e.targetComponentTypes)}</Fact>
              <Fact name="How it may be collected">{e.methods.map((m) => WAYS[m]).join(", ")}</Fact>
              <Fact name="How often">{e.frequency === null ? null : label(e.frequency)}</Fact>
              <Fact name="Coverage">{e.coverage === null ? null : label(e.coverage)}</Fact>
              <Fact name="Valid for">{e.validityDays === null ? null : `${String(e.validityDays)} days`}</Fact>
              <Fact name="A person reviews it">
                {e.reviewRequired === null
                  ? null
                  : e.reviewRequired
                    ? `Yes${e.reviewerRole === null ? "" : `: ${label(e.reviewerRole)}`}`
                    : "No"}
              </Fact>
            </dl>
          </details>
          {props.onAssign && e.state === "planned" && (
            <button
              type="button"
              aria-label={`Name owner or component of ${nameOf(e)}`}
              onClick={() => {
                props.onAssign?.(e.evidencePlanEntryId);
              }}
            >
              Name owner or component
            </button>
          )}
        </li>
      ))}
    </ul>
  );
}

function Assign({ entry, owners, done }: { entry: Entry; owners: Owner[]; done: (saved: boolean) => void }) {
  const [owner, setOwner] = useState(entry.ownerUserId ?? "");
  const [component, setComponent] = useState(entry.targetComponent ?? "");
  const { submit, busy, error } = useSubmit<Entry>(
    `/evidence-plan-entries/${encodeId(entry.evidencePlanEntryId)}/assignment`,
    () => {
      done(true);
    },
    { etag: entry.etag },
  );
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    heading.current?.focus(); // the keyboard continues in the form
  }, []);
  const options = ownerOptions(owners);
  if (entry.ownerUserId !== null && !options.some((o) => o.value === entry.ownerUserId)) {
    options.unshift({ value: entry.ownerUserId, text: "Present owner (can no longer upload)" });
  }
  const change = {
    ...(owner !== "" && owner !== entry.ownerUserId && { ownerUserId: owner }),
    ...(component.trim() !== "" && component.trim() !== entry.targetComponent && { targetComponent: component.trim() }),
  };
  return (
    <form
      className="panel"
      aria-labelledby="assign"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy) return;
        if (Object.keys(change).length === 0) done(false);
        else void submit(change);
      }}
    >
      <h2 id="assign" tabIndex={-1} ref={heading}>
        {nameOf(entry)}
      </h2>
      <SelectField label="Owner" value={owner} options={options} empty="Unknown" onChange={setOwner} />
      <TextField
        label="Component"
        value={component}
        maxLength={128}
        optional
        hint="As it is named in the architecture or under “Scope”."
        onChange={setComponent}
      />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save
      </button>{" "}
      <button
        type="button"
        onClick={() => {
          done(false);
        }}
      >
        Cancel
      </button>
    </form>
  );
}
