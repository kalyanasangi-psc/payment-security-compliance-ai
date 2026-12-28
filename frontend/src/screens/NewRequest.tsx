import { useState } from "react";
import { useNavigate, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, useSubmit } from "../api/hooks";
import { label } from "../ui/labels";
import { DateField, Failure, Load, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";
import { ownersOf, today, tooNarrow } from "./Requests";

type Definition = Schemas["EvidenceDefinition"];

/** Asks a colleague for one piece of evidence that the compliance pack defines. */
export function NewRequest() {
  const id = encodeId(useParams().assessmentId);
  const definitions = useLoad<Schemas["EvidenceDefinitionList"]>(`/assessments/${id}/evidence-definitions`);
  const members = useAll<Schemas["TenantMember"]>("/memberships");
  if (tooNarrow(members)) {
    return (
      <>
        <ScreenTitle>Ask for evidence</ScreenTitle>
        <p role="alert">Only those who are responsible for the whole company can choose whom to ask.</p>
      </>
    );
  }
  return (
    <>
      <ScreenTitle>Ask for evidence</ScreenTitle>
      <Load of={definitions}>
        {(defined) => (
          <Load of={members}>{(all) => <Form definitions={defined.items} owners={ownersOf(all)} />}</Load>
        )}
      </Load>
    </>
  );
}

function Form({ definitions, owners }: { definitions: Definition[]; owners: { value: string; text: string }[] }) {
  const { organizationId, assessmentId } = useParams();
  const id = encodeId(assessmentId);
  const requirements = useLoad<{ items: Schemas["requirementStatus"][] }>(`/assessments/${id}/requirements?limit=200`);
  const navigate = useNavigate();
  const [chosen, setChosen] = useState("");
  const [owner, setOwner] = useState("");
  const [due, setDue] = useState("");
  const [despite, setDespite] = useState(false);
  const { submit, busy, error } = useSubmit(`/assessments/${id}/evidence-requests`, () => {
    void navigate(`/organizations/${encodeId(organizationId)}/assessments/${id}/requests`);
  });
  const free = definitions.filter((d) => d.requested !== true);
  const definition = free.find((d) => d.definitionId === chosen);
  const existing = definition?.acceptedEvidence ?? 0;
  if (definitions.length === 0) return <p>The compliance pack asks for no evidence in this assessment.</p>;
  if (free.length === 0) return <p>Everything the compliance pack asks for has been requested already.</p>;
  return (
    <form
      className="panel"
      aria-label="Ask for evidence"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) {
          void submit({ definitionId: chosen, ownerUserId: owner, dueDate: due, despiteExistingEvidence: despite });
        }
      }}
    >
      <SelectField
        label="Evidence"
        value={chosen}
        options={free.map((d) => ({ value: d.definitionId, text: d.title }))}
        onChange={(value) => {
          setChosen(value);
          setDespite(false);
        }}
      />
      {definition && (
        <dl>
          <dt>Requirements</dt>
          <dd>
            {definition.requirementIds
              .map((r) => {
                const status =
                  requirements.status === "ready"
                    ? requirements.data.items.find((s) => s.requirementId === r)
                    : undefined;
                return status ? `${r} (applicability: ${label(status.applicability).toLowerCase()})` : r;
              })
              .join(", ")}
          </dd>
          <dt>Kind and frequency</dt>
          <dd>
            {label(definition.evidenceType)}, {label(definition.frequency).toLowerCase()}, valid for{" "}
            {definition.validityDays} days
          </dd>
          <dt>Already there</dt>
          <dd>{existing === 0 ? "Nothing" : `${String(existing)} that passed the checks`}</dd>
        </dl>
      )}
      <SelectField label="Owner" value={owner} options={owners} onChange={setOwner} />
      <DateField label="Due date" value={due} min={today()} onChange={setDue} />
      {existing > 0 && (
        <label className="choice">
          <input
            type="checkbox"
            required
            checked={despite}
            onChange={(e) => {
              setDespite(e.target.checked);
            }}
          />
          The evidence that is already there is not enough. Ask anyway.
        </label>
      )}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Ask
      </button>
    </form>
  );
}
