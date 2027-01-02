import { useState } from "react";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, OnlyFor, Reasons, SelectField, TextArea } from "../ui/parts";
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
  collection:
    "Collect the evidence. Every requirement that applies needs a request or a file. Where there is none, record under the requirement that the evidence is missing.",
  validation: "Check under Requirements what the evidence of each one shows.",
  verification: "A second person confirms every critical result under Reviews.",
  gap_analysis: "Look at the open gaps under Gaps and plan measures.",
  remediation: "Work on the measures under Gaps.",
  reporting: "Create a gap assessment under Reports. The final review starts from one that shows the present results.",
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
                <Completion key={step.to} assessment={assessment} blocking={step.blocking} results={p.results} unread={p.unreadEvidence} changed={changed} />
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
            {!moves && p.nextSteps.some((step) => !step.completion && step.blocking.length === 0) && (
              <OnlyFor action="transitionAssessmentLifecycle" what="start a step by hand" />
            )}
            {error && <Failure error={error} />}
            {assessment.immutable && may(membership, "requestNewAssessmentVersion") && <NewVersion assessment={assessment} />}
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
  results: Progress["results"];
  unread: Progress["unreadEvidence"];
  changed: (() => void) | undefined;
}) {
  const { assessment, blocking, results, unread, changed } = props;
  const membership = useMembership();
  const [despite, setDespite] = useState(false);
  if (blocking.length > 0) {
    return (
      <>
        <h3>Missing for the completion</h3>
        <Reasons of={blocking} />
      </>
    );
  }
  if (!may(membership, "requestCompletion")) {
    return (
      <>
        <p>Ready for the completion.</p>
        <OnlyFor action="requestCompletion" what="complete the assessment" />
      </>
    );
  }
  return (
    <PasskeyForm
      title="Complete the assessment"
      statement={`I complete the internal review “${assessment.name}”, version ${String(assessment.currentVersionNo)}. It can no longer be changed. This is not a certification.`}
      path={`/assessments/${encodeId(assessment.assessmentId)}/completion`}
      body={{ resultsFingerprint: results.fingerprint, ...(despite && { despiteUnreadEvidence: true }) }}
      terms={{
        etag: assessment.etag,
        approval: { action: "requestCompletion", resourceType: "assessment", resourceId: assessment.assessmentId },
      }}
      onDone={() => changed?.()}
    >
      <p>These are the results you confirm:</p>
      <ul>
        {Object.entries(results.findings).map(([finding, count]) => (
          <li key={finding}>
            {label(finding)}: {count}
          </li>
        ))}
      </ul>
      {unread.length > 0 && (
        <div className="warning">
          <p>
            <strong>Nobody has recorded what these files show:</strong>
          </p>
          <ul>
            {unread.map((u) => (
              <li key={u.requirementId}>
                {u.requirementId}: {u.files === 1 ? "1 file" : `${String(u.files)} files`}
              </li>
            ))}
          </ul>
          <label className="choice">
            <input
              type="checkbox"
              required
              checked={despite}
              onChange={(e) => {
                setDespite(e.target.checked);
              }}
            />
            Complete the assessment without them.
          </label>
        </div>
      )}
    </PasskeyForm>
  );
}

/** A closed version never changes; work goes on in the next one, once somebody has approved it. */
function NewVersion({ assessment }: { assessment: Summary }) {
  const [open, setOpen] = useState(false);
  const [why, setWhy] = useState("");
  const [asked, setAsked] = useState(false);
  const [target, setTarget] = useState("");
  const packs = useLoad<Schemas["PackSummary"][]>("/packs");
  const { submit, busy, error } = useSubmit(`/assessments/${encodeId(assessment.assessmentId)}/versions`, () => {
    setAsked(true);
  });
  const pinned = assessment.packs[0];
  if (asked) return <p role="status">Asked for. Somebody else has to approve it under Reviews.</p>;
  if (!open) {
    return (
      <p>
        <button
          type="button"
          onClick={() => {
            setOpen(true);
          }}
        >
          Ask for a new version…
        </button>
      </p>
    );
  }
  const newer =
    packs.status === "ready" && pinned
      ? (packs.data.find((p) => p.packId === pinned.packId)?.versions ?? []).filter(
          (v) => v.state === "published" && v.version !== pinned.packVersion,
        )
      : [];
  return (
    <form
      aria-label="Ask for a new version"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || !pinned) return;
        void submit({
          reason: why.trim(),
          ...(target !== "" && { migrateTo: [{ packId: pinned.packId, packVersion: target }] }),
        });
      }}
    >
      <h3>New version</h3>
      <p>It starts from the beginning. This version stays as it is.</p>
      {newer.length > 0 && (
        <SelectField
          label="Compliance pack"
          value={target}
          empty={`As before (${pinned?.packVersion ?? ""})`}
          options={newer.map((v) => ({ value: v.version, text: v.version }))}
          onChange={setTarget}
        />
      )}
      <TextArea label="Why a new version is needed" value={why} onChange={setWhy} />
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Ask for it
      </button>
    </form>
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
