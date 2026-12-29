import { useState } from "react";
import type { ApiError, Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { label } from "../ui/labels";
import { DateField, Failure, Load, SelectField, TextArea } from "../ui/parts";
import { today } from "./Requests";

export interface Plan {
  recommendation: string;
  securityImpact: string;
  priority: string;
  affectedComponents: string[];
  ownerUserId: string;
  dueDate: string;
  retestRequired: boolean;
}

const PRIORITIES = ["critical", "high", "medium", "low"].map((value) => ({ value, text: label(value) }));
const lines = (text: string) => [...new Set(text.split("\n").map((l) => l.trim()).filter((l) => l !== ""))];

/** What is to be done, by whom and until when; for a new measure and for changing one. */
export function MeasureForm(props: {
  assessmentId: string;
  title: string;
  button: string;
  plan?: Plan;
  /** Words to start from. */
  draft?: Pick<Plan, "recommendation" | "securityImpact" | "priority">;
  busy: boolean;
  error: ApiError | undefined;
  send: (plan: Plan) => void;
  cancel?: () => void;
}) {
  const { plan } = props;
  const owners = useLoad<Schemas["EvidenceRequestOwnerList"]>(`/assessments/${props.assessmentId}/remediation-owners`);
  const [recommendation, setRecommendation] = useState((plan ?? props.draft)?.recommendation ?? "");
  const [impact, setImpact] = useState((plan ?? props.draft)?.securityImpact ?? "");
  const [priority, setPriority] = useState((plan ?? props.draft)?.priority ?? "");
  const [components, setComponents] = useState(plan?.affectedComponents.join("\n") ?? "");
  const [owner, setOwner] = useState(plan?.ownerUserId ?? "");
  const [due, setDue] = useState(plan?.dueDate ?? "");
  const [retest, setRetest] = useState(plan?.retestRequired ?? true);
  return (
    <Load of={owners}>
      {({ items }) => {
        const options = items.map((o) => ({ value: o.userId, text: o.email }));
        if (plan && !options.some((o) => o.value === plan.ownerUserId)) {
          options.unshift({ value: plan.ownerUserId, text: "Present person (can no longer be chosen)" });
        }
        if (options.length === 0) return <p>Nobody can be made responsible for this product yet.</p>;
        return (
          <form
            className="panel"
            aria-label={props.title}
            onSubmit={(e) => {
              e.preventDefault();
              if (props.busy) return;
              props.send({
                recommendation: recommendation.trim(),
                securityImpact: impact.trim(),
                priority,
                affectedComponents: lines(components),
                ownerUserId: owner,
                dueDate: due,
                retestRequired: retest,
              });
            }}
          >
            <h2>{props.title}</h2>
            <TextArea label="What is to be done" value={recommendation} onChange={setRecommendation} />
            <TextArea label="What can happen if it is not done" value={impact} onChange={setImpact} />
            <TextArea label="Affected components, one per line" value={components} onChange={setComponents} />
            <SelectField label="Priority" value={priority} options={PRIORITIES} onChange={setPriority} />
            <SelectField label="Responsible person" value={owner} options={options} onChange={setOwner} />
            <DateField
              label="Due date"
              value={due}
              {...(due !== plan?.dueDate && { min: today() })}
              onChange={setDue}
            />
            <label className="choice">
              <input
                type="checkbox"
                checked={retest}
                onChange={(e) => {
                  setRetest(e.target.checked);
                }}
              />
              Test again after the repair
            </label>
            {props.error && <Failure error={props.error} />}
            <button type="submit" className="primary" aria-disabled={props.busy}>
              {props.button}
            </button>{" "}
            {props.cancel && (
              <button type="button" onClick={props.cancel}>
                Cancel
              </button>
            )}
          </form>
        );
      }}
    </Load>
  );
}
