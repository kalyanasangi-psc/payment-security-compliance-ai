import { useState } from "react";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, Reasons, TextArea } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

type Summary = Schemas["AssessmentSummary"];
type Progress = Schemas["AssessmentProgress"];

/** What is to be done in a state, where it is not obvious from its name. */
const TASKS: Partial<Record<string, string>> = {
  created: "Start with the discovery.",
  discovery: "Check the product, the environment and the compliance pack.",
  profile_confirmation: "A second person confirms the product, the environment and the compliance pack under Reviews.",
  scoping: "Say under Scope which components are in scope and which are not.",
  scope_review: "A second person approves every component that is out of scope.",
  applicability: "Decide under Requirements which requirements apply.",
  planning: "Ask your colleagues for evidence under Evidence requests.",
  collection: "Collect the evidence.",
  validation: "Check the evidence of every requirement.",
  final_review: "Check the findings. After completion nothing can be changed any more.",
};

/** Where the assessment stands, what comes next and what is still missing for it. */
export function NextSteps({ assessment, changed }: { assessment: Summary; changed: (() => void) | undefined }) {
  const id = encodeId(assessment.assessmentId);
  const progress = useLoad<Progress>(`/assessments/${id}/progress`);
  const membership = useMembership();
  const { submit, busy, error } = useSubmit(`/assessments/${id}/lifecycle-transitions`, () => changed?.(), {
    etag: assessment.etag,
  });
  const moves = may(membership, "transitionAssessmentLifecycle");
  const task = TASKS[assessment.lifecycleState];
  return (
    <section className="panel" aria-labelledby="next-steps">
      <h2 id="next-steps">Next steps</h2>
      {task !== undefined && <p>{task}</p>}
      <Load of={progress}>
        {(p) => (
          <>
            {p.nextSteps.length === 0 && <p>This version of the assessment is closed.</p>}
            {p.nextSteps.map((step) =>
              step.completion ? (
                <Completion key={step.to} assessment={assessment} blocking={step.blocking} changed={changed} />
              ) : (
                <div key={step.to}>
                  {step.blocking.length > 0 ? (
                    <>
                      <h3>Missing for “{label(step.to)}”</h3>
                      <Reasons of={step.blocking} />
                    </>
                  ) : moves ? (
                    <p>
                      <button type="button" aria-disabled={busy} onClick={() => void (busy || submit({ to: step.to }))}>
                        Continue with: {label(step.to)}
                      </button>
                    </p>
                  ) : (
                    <p>Ready for: {label(step.to)}</p>
                  )}
                </div>
              ),
            )}
            {error && <Failure error={error} />}
            {p.cancellable && may(membership, "requestCompletion") && (
              <Cancel busy={busy} send={(rationale) => void submit({ to: "cancelled", rationale })} />
            )}
          </>
        )}
      </Load>
    </section>
  );
}

function Completion(props: {
  assessment: Summary;
  blocking: Schemas["Violation"][];
  changed: (() => void) | undefined;
}) {
  const { assessment, blocking, changed } = props;
  const membership = useMembership();
  if (blocking.length > 0) {
    return (
      <>
        <h3>Missing for the completion</h3>
        <Reasons of={blocking} />
      </>
    );
  }
  if (!may(membership, "requestCompletion")) return <p>Ready for the completion.</p>;
  return (
    <PasskeyForm
      title="Complete the assessment"
      statement={`I complete the internal review “${assessment.name}”, version ${String(assessment.currentVersionNo)}. It can no longer be changed. This is not a certification.`}
      path={`/assessments/${encodeId(assessment.assessmentId)}/completion`}
      body={{}}
      terms={{
        etag: assessment.etag,
        approval: { action: "requestCompletion", resourceType: "assessment", resourceId: assessment.assessmentId },
      }}
      onDone={() => changed?.()}
    />
  );
}

function Cancel({ busy, send }: { busy: boolean; send: (reason: string) => void }) {
  const [open, setOpen] = useState(false);
  const [why, setWhy] = useState("");
  if (!open) {
    return (
      <p>
        <button
          type="button"
          onClick={() => {
            setOpen(true);
          }}
        >
          Cancel this assessment…
        </button>
      </p>
    );
  }
  return (
    <form
      aria-label="Cancel this assessment"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) send(why.trim());
      }}
    >
      <p>
        <strong>A cancelled assessment cannot be continued.</strong> It stays readable.
      </p>
      <TextArea label="Why it is cancelled" value={why} onChange={setWhy} />
      <button type="submit" aria-disabled={busy}>
        Cancel the assessment for good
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
