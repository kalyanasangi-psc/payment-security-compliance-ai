import { useState } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { useSubmit, type Loaded } from "../api/hooks";
import { may, useMembership } from "../session";
import { age } from "../ui/age";
import { label } from "../ui/labels";
import { Choices, Failure, Load, SelectField, TextArea } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

type Detail = Schemas["RequirementDetail"];
type Verdict = Schemas["TransitionVerdict"];
type Evidence = Schemas["RequirementEvidence"];
type Reading = Evidence["items"][number]["readings"][number];

const APPLIES = ["applicable", "conditionally_applicable"];
const CONCLUDED = ["satisfied", "not_satisfied", "not_applicable"];

/** The answers in the words of the compliance pack. */
export function answers(reading: Reading, definitions: Evidence["definitions"]): string[] {
  const questions = definitions.find((d) => d.definitionId === reading.definitionId)?.questions ?? [];
  return Object.entries(reading.answers).map(([fact, value]) => {
    const text = questions.find((q) => q.fact === fact)?.text ?? label(fact);
    return `${text} ${value === true ? "Yes" : value === false ? "No" : String(value)}`;
  });
}

export const recordedBy = (r: Reading) => (r.recordedByMe ? "you" : (r.recordedBy ?? "somebody who is no longer known"));

/** The evidence of a requirement and what people read in it. */
export function EvidenceOf({ evidence }: { evidence: Loaded<Evidence> }) {
  return (
    <>
      <h2>Evidence</h2>
      <Load of={evidence}>
        {(e) =>
          e.items.length === 0 ? (
            <p>There is no evidence for this requirement yet.</p>
          ) : (
            <ul className="entries">
              {e.items.map((item) => (
                <li key={item.evidenceId}>
                  <p>
                    <Link to={`evidence/${encodeId(item.evidenceId)}`}>{item.fileName}</Link>{" "}
                    <span className="hint">
                      {label(item.trustLevel)}, {new Date(item.acceptedAt).toLocaleDateString()} ({age(item.acceptedAt)})
                    </span>
                  </p>
                  {item.shared && <p className="hint">From a linked assessment, checked for this standard.</p>}
                  {!item.counts && (
                    <p className="hint">From before the repair that was accepted. It no longer counts.</p>
                  )}
                  {item.readings.length === 0 && <p className="hint">Nobody has recorded yet what it shows.</p>}
                  {item.readings.map((r) => (
                    <div key={r.definitionId}>
                      {answers(r, e.definitions).map((text) => (
                        <p key={text}>{text}</p>
                      ))}
                      <p className="hint">
                        Recorded by {recordedBy(r)}; evidence from {new Date(r.evidenceDate).toLocaleDateString()}
                      </p>
                    </div>
                  ))}
                </li>
              ))}
            </ul>
          )
        }
      </Load>
    </>
  );
}

const JUDGEMENTS = {
  evidenceValidation: {
    title: "Is the evidence sufficient?",
    label: "Evidence check",
    values: ["sufficient", "insufficient", "missing", "outdated", "conflicting", "invalid", "specialist_review_required"],
  },
  finding: {
    title: "Is the requirement satisfied?",
    label: "Finding",
    values: [
      "satisfied",
      "not_satisfied",
      "insufficient_evidence",
      "missing_evidence",
      "conflicting_evidence",
      "assessment_in_progress",
    ],
  },
} as const;

/** A reason that shows something; Core has the same rule (`Reasons`). */
const VISIBLE = /[^\s\p{C}\p{Z}\p{Mn}\u115f\u1160\u3164\uffa0\u2800]/u;

/** An older record may say "missing" without the reason that the step to the validation needs. */
const unexplained = (detail: Detail) => {
  const last = detail.proposals.find((p) => p.dimension === "evidenceValidation");
  return !(last?.source === "human" && last.proposedValue === "missing" && VISIBLE.test(last.rationale ?? ""));
};

/** A judgement with the evidence it rests on. The rules of the compliance pack may lower it. */
export function Judgement(props: {
  dimension: keyof typeof JUDGEMENTS;
  detail: Detail;
  evidence: Loaded<Evidence>;
  path: string;
  done: (verdict: Verdict) => void;
}) {
  const { dimension, detail, evidence, path, done } = props;
  const { title, values, label: field } = JUDGEMENTS[dimension];
  const now = detail.status[dimension];
  const applicability = detail.status.applicability;
  const [value, setValue] = useState("");
  const [cited, setCited] = useState<string[]>([]);
  const [why, setWhy] = useState("");
  const terms = detail.status.etag === undefined ? {} : { etag: detail.status.etag };
  const { submit, busy, error } = useSubmit<Verdict>(`${path}/proposals`, done, terms);
  const doesNotApply = applicability === "not_applicable";
  if (!APPLIES.includes(applicability) && !(doesNotApply && dimension === "finding")) return null;
  const offered: readonly string[] = doesNotApply ? ["not_applicable"] : values;
  // Nobody can accept that evidence is missing, so an assessor decides it by saying the same.
  const again =
    (dimension === "finding" && ["insufficient_evidence", "missing_evidence"].includes(now)) ||
    (dimension === "evidenceValidation" && now === "missing" && unexplained(detail));
  const options = offered.filter((v) => v !== now || again);
  if (options.length === 0) return null;
  const items = evidence.status === "ready" ? evidence.data.items : [];
  return (
    <form
      className="panel"
      aria-label={title}
      onSubmit={(e) => {
        e.preventDefault();
        if (busy) return;
        void submit({ dimension, proposedValue: value, rationale: why.trim(), evidenceIds: cited });
      }}
    >
      <h2>{title}</h2>
      <SelectField
        label={field}
        value={value}
        options={options.map((v) => ({ value: v, text: v === now ? `${label(v)} (confirm)` : label(v) }))}
        onChange={setValue}
      />
      {value === "specialist_review_required" && (
        <p className="hint">This informs nobody. Ask the specialist yourself and record the result here afterwards.</p>
      )}
      {!doesNotApply && items.length > 0 && (
        <Choices
          legend="Evidence you rely on"
          options={items.map((i) => ({ value: i.evidenceId, text: i.fileName }))}
          chosen={cited}
          onChange={setCited}
        />
      )}
      <TextArea label="Reason" value={why} onChange={setWhy} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save
      </button>
    </form>
  );
}

const DECISIONS = [
  { value: "accept", text: "Accept", statement: "I accept this result." },
  { value: "reject", text: "Send back", statement: "I do not accept this result. The requirement is assessed again." },
];

/** A second person accepts what was concluded, or sends it back. */
export function Acceptance({ detail, path, assessmentId, done }: {
  detail: Detail;
  path: string;
  assessmentId: string;
  done: () => void;
}) {
  const accepts = may(useMembership(), "acceptRequirementConclusion");
  const [decision, setDecision] = useState("");
  const [comment, setComment] = useState("");
  const { status } = detail;
  if (!CONCLUDED.includes(status.finding)) return null;
  if (status.humanAcceptance) {
    return <p>A second person has accepted this result.</p>;
  }
  if (!accepts || status.etag === undefined) {
    return <p className="hint">A second person has to accept this result.</p>;
  }
  if (detail.proposals.some((p) => p.byMe && ["finding", "evidenceValidation"].includes(p.dimension))) {
    return <p className="hint">You proposed this yourself. Somebody else has to accept it.</p>;
  }
  const choice = DECISIONS.find((d) => d.value === decision);
  return (
    <PasskeyForm
      title="Your acceptance"
      statement={choice?.statement ?? "Choose a decision first."}
      path={`${path}/acceptance`}
      body={{ decision, ...(comment.trim() !== "" && { comment: comment.trim() }) }}
      terms={{
        etag: status.etag,
        approval: {
          action: "acceptRequirementConclusion",
          resourceType: "requirement_status",
          resourceId: `${assessmentId}:${status.requirementId}`,
        },
      }}
      onDone={done}
    >
      <p>
        The result is “{label(status.finding)}”. {detail.proposals[0] && "The reasons are under “Proposals and reasons”."}
      </p>
      <SelectField label="Decision" value={decision} options={DECISIONS} onChange={setDecision} />
      <TextArea label="Comment" required={decision === "reject"} value={comment} onChange={setComment} />
    </PasskeyForm>
  );
}
