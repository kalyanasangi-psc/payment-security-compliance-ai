import { useState } from "react";
import { useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { Failure, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Definition = Schemas["EvidenceDefinition"];
type Common = Definition["alsoFor"][number];
const key = (d: Common) => `${d.assessmentId} ${d.definitionId}`;

/** Offers evidence to a linked assessment whose standard looks at the same control. */
export function OfferEvidence(props: { evidenceId: string; version: number; requirementIds: string[] }) {
  const id = encodeId(useParams().assessmentId);
  const definitions = useLoad<Schemas["EvidenceDefinitionList"]>(`/assessments/${id}/evidence-definitions`);
  const [chosen, setChosen] = useState("");
  const [offered, setOffered] = useState(false);
  const { submit, busy, error } = useSubmit(`/evidence/records/${encodeId(props.evidenceId)}/offers`, () => {
    setOffered(true);
    setChosen("");
  });
  if (definitions.status === "failed") return <Failure error={definitions.error} retry={definitions.reload} />;
  if (definitions.status === "loading") return null;
  const targets = new Map<string, Common>();
  for (const d of definitions.data.items) {
    if (!d.requirementIds.some((r) => props.requirementIds.includes(r))) continue;
    for (const also of d.alsoFor) targets.set(key(also), also);
  }
  if (targets.size === 0) return null;
  return (
    <form
      className="panel"
      aria-label="Offer to a linked assessment"
      onSubmit={(e) => {
        e.preventDefault();
        const target = targets.get(chosen);
        if (busy || !target) return;
        setOffered(false);
        void submit({
          evidenceVersion: props.version,
          assessmentId: target.assessmentId,
          definitionId: target.definitionId,
        });
      }}
    >
      <h2>Offer to a linked assessment</h2>
      <p>The same control matters there too. It counts there only after an assessor has checked it for that standard.</p>
      <SelectField
        label="For"
        value={chosen}
        options={[...targets].map(([value, d]) => ({ value, text: `${d.assessmentName} (${d.packId}): ${d.title}` }))}
        onChange={setChosen}
      />
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Offer
      </button>
      <p role="status">{offered && "Offered. An assessor has to check it there."}</p>
    </form>
  );
}
