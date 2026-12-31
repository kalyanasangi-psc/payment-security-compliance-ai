import { useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";

type Decision = Schemas["ScopeDecision"];
type Category = Schemas["ScopeCategory"];
type Summary = Schemas["AssessmentSummary"];
const options = (codes: string[]) => codes.map((value) => ({ value, text: label(value) }));

function approval(d: Decision): string {
  if (d.decision === "in") return "No approval needed";
  if (d.approvalState === "pending") return "Waiting for approval";
  return label(d.approvalState);
}

export function Scope() {
  const id = encodeId(useParams().assessmentId);
  const membership = useMembership();
  const decisions = useLoad<Decision[]>(`/assessments/${id}/scope-decisions`);
  const assessment = useLoad<Summary>(`/assessments/${id}`);
  const [again, setAgain] = useState<Decision>();
  // Kept here: the list and the form start afresh after every decision.
  const [saved, setSaved] = useState("");
  const form = useRef<HTMLDivElement>(null);
  const open = assessment.status === "ready" && ["scoping", "scope_review"].includes(assessment.data.lifecycleState);
  const proposes = open && may(membership, "proposeScopeDecision");
  return (
    <>
      <ScreenTitle>Scope</ScreenTitle>
      <p>
        Every component is in scope or out of scope, with a reason. A second person approves what is out of scope.
      </p>
      {assessment.status === "ready" && !open && (
        <p className="hint">Components are decided while the assessment is in “Scoping” or “Scope review”.</p>
      )}
      {assessment.status === "failed" && <Failure error={assessment.error} retry={assessment.reload} />}
      <p role="status">{saved}</p>
      <Load of={decisions}>
        {(all) => (
          <>
            {all.length === 0 ? (
              <p>No component has been decided yet.</p>
            ) : (
              <div className="scroll">
                <table>
                  <caption className="visually-hidden">Components and whether they are in scope</caption>
                  <thead>
                    <tr>
                      <th scope="col">Component</th>
                      <th scope="col">Decision</th>
                      <th scope="col">Reason</th>
                      <th scope="col">Approval</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {all.map((d) => (
                      <tr key={d.scopeDecisionId}>
                        <th scope="row">
                          {d.componentRef}
                          {d.categoryLabel && <p className="hint">{d.categoryLabel}</p>}
                        </th>
                        <td>{label(d.decision)}</td>
                        <td>
                          <span className="written">{d.justification}</span>
                          {d.source === "ai" && (
                            <p className="hint">Written by the AI. The rules calculated the result from confirmed facts.</p>
                          )}
                        </td>
                        <td>
                          {approval(d)}
                          {d.reviewId && may(membership, "decideReview") && (
                            <p>
                              <Link to={`/reviews/${d.reviewId}`} aria-label={`See the review of ${d.componentRef}`}>
                                See the review
                              </Link>
                            </p>
                          )}
                        </td>
                        <td>
                          {proposes && (
                            <button
                              type="button"
                              aria-label={`Decide again on ${d.componentRef}`}
                              onClick={() => {
                                setAgain(d);
                                form.current?.querySelector("input")?.focus();
                              }}
                            >
                              Decide again
                            </button>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            <div ref={form}>
              {proposes && (
                <Propose
                  id={id}
                  before={again}
                  done={(text) => {
                    setSaved(text);
                    setAgain(undefined);
                    if (decisions.status === "ready") decisions.reload();
                  }}
                />
              )}
            </div>
          </>
        )}
      </Load>
    </>
  );
}

type ProposeProps = { id: string; before: Decision | undefined; done: (text: string) => void };

/** The kinds of components come from the standard of this assessment. */
function Propose(props: ProposeProps) {
  const categories = useLoad<Category[]>(`/assessments/${props.id}/scope-categories`);
  return <Load of={categories}>{(all) => <ProposeForm key={props.before?.scopeDecisionId ?? "new"} {...props} categories={all} />}</Load>;
}

function ProposeForm({ id, before, done, categories }: ProposeProps & { categories: Category[] }) {
  const [component, setComponent] = useState(before?.componentRef ?? "");
  // An earlier kind stays chosen only if it still means the same: a standard can reuse its identifier.
  const same = categories.find((c) => c.categoryId === before?.category && c.label === before.categoryLabel);
  const [category, setCategory] = useState(same?.categoryId ?? "");
  const [decision, setDecision] = useState<string>(before?.decision ?? "");
  const [why, setWhy] = useState(before?.justification ?? "");
  const kinds = categories.filter((c) => c.decision === decision);
  // One that is kept from an earlier decision counts only if the standard still has it for this one.
  const kind = kinds.some((c) => c.categoryId === category) ? category : "";
  const { submit, busy, error } = useSubmit<Decision>(`/assessments/${id}/scope-decisions`, (made) => {
    setComponent("");
    setCategory("");
    setDecision("");
    setWhy("");
    done(
      made.decision === "out"
        ? `“${made.componentRef}” is waiting for the approval of a second person.`
        : `“${made.componentRef}” is in scope.`,
    );
  });
  return (
    <>
      <form
        className="panel"
        aria-labelledby="propose-scope"
        onSubmit={(e) => {
          e.preventDefault();
          if (busy) return;
          void submit({
            componentRef: component.trim(),
            ...(kind && { category: kind }),
            decision,
            justification: why.trim(),
          });
        }}
      >
        <h2 id="propose-scope">Decide on a component</h2>
        <TextField label="Component" value={component} onChange={setComponent} />
        <SelectField label="Decision" value={decision} options={options(["in", "out"])} onChange={setDecision} />
        {kinds.length > 0 && (
          <SelectField
            label="Kind"
            value={kind}
            options={kinds.map((c) => ({ value: c.categoryId, text: c.label }))}
            onChange={setCategory}
          />
        )}
        <TextArea label="Reason" value={why} onChange={setWhy} />
        {error && <Failure error={error} />}
        <button type="submit" className="primary" aria-disabled={busy}>
          Save
        </button>
      </form>
    </>
  );
}
