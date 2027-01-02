import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { AiOpinions, useAiResults } from "../ui/ai";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle, TextArea } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { known } from "../ui/reasons";
import { encodeId } from "./ids";

type Detail = Schemas["ReviewDetail"];

// Values of these are codes of the API; all others are names or text and stay as they are written.
const CODES = ["applicability", "finding", "changed_evidence", "ai_opinion", "cause", "evidence_state", "rules_state", "trust_level", "source", "decision", "dimension", "environment_kind", "facts_state", "previous_value", "proposed_value", "proof_state", "retest_required", "report_type", "report_label", "results_since", "plan_since", "tests_again"];

/** Shown in another way, or not worth showing. */
const HIDDEN = ["measure"];

const TIMES = ["measure_opened", "created_at", "not_before", "not_after", "signed_at", "document_at", "valid_until"];

const NAMED_AFTER_ASSESSMENT = ["profile_confirmation", "migration_approval"];

export function Review() {
  const id = encodeId(useParams().reviewId);
  const review = useLoad<Detail>(`/reviews/${id}`);
  const [done, setDone] = useState("");
  const reload = (text: string) => {
    setDone(text);
    if (review.status === "ready") review.reload();
  };
  return (
    <>
      {review.status === "failed" && <ScreenTitle>Review</ScreenTitle>}
      <Load of={review}>
        {(r) => {
          const { task } = r;
          const base = `/organizations/${encodeId(task.organizationId)}/assessments/${encodeId(task.assessmentId)}`;
          const measure = r.details.find((d) => d.name === "measure");
          return (
            <>
              <ScreenTitle>{label(task.kind)}</ScreenTitle>
              <p role="status">{done}</p>
              <dl>
                <dt>Assessment</dt>
                <dd>
                  <Link to={base}>{task.assessmentName}</Link>
                </dd>
                {r.title !== null && !NAMED_AFTER_ASSESSMENT.includes(task.kind) && (
                  <>
                    <dt>About</dt>
                    <dd>{r.title}</dd>
                  </>
                )}
                {r.details.filter((d) => (d.name !== "source" || d.value !== "human") && !HIDDEN.includes(d.name) && (d.name !== "ai_opinion" || r.decision === null)).map((d, i) => (
                  <div key={`${String(i)} ${d.name}`} className="pair">
                    <dt>{label(d.name)}</dt>
                    <dd className="written">{CODES.includes(d.name) ? label(d.value) : TIMES.includes(d.name) ? new Date(d.value).toLocaleString() : d.value}</dd>
                  </div>
                ))}
                <dt>{byAi(r) ? "AI run started by" : "Asked by"}</dt>
                <dd>{r.requestedByMe ? "You" : (r.requestedBy ?? (r.systemRaised ? "The platform" : UNKNOWN))}</dd>
                <dt>Due</dt>
                <dd>{new Date(task.dueAt).toLocaleDateString()}</dd>
              </dl>
              {["not_applicable_approval", "remediation_closure", "finding_acceptance", "verification_escalation", "ai_review_request"].includes(task.kind) && r.details[0] && (
                <p>
                  <Link to={`${base}/requirements/${encodeId(r.details[0].value)}`}>See the requirement</Link>
                </p>
              )}
              {task.kind === "change_confirmation" && r.details.some((d) => ["applicability", "finding"].includes(d.name)) && r.title !== null && (
                <p>
                  <Link to={`${base}/requirements/${encodeId(r.title)}`}>See the requirement</Link>
                </p>
              )}
              {task.kind === "change_confirmation" && task.status !== "decided" && (
                <p>
                  By approving you confirm that this decision still holds. If you reject it, it has to be decided again
                  before the assessment goes on.
                </p>
              )}
              {task.kind === "verification_escalation" && task.status !== "decided" && (
                <p>
                  By approving you confirm this result on exactly this evidence and these answers. Read the evidence
                  first. If something changes later, your confirmation no longer counts.
                </p>
              )}
              {measure && (
                <p>
                  <Link to={`${base}/measures/${encodeId(measure.value)}`}>See the measure and its history</Link>
                </p>
              )}
              {task.kind === "test_plan_approval" && (
                <p>
                  By approving you permit exactly this plan. Any change of it needs a new signature and a new approval.{" "}
                  <Link to={`${base}/tests`}>See the tests and the plan</Link>
                </p>
              )}
              {task.kind === "report_approval" && (
                <p>
                  <Link to={`${base}/reports/${encodeId(task.subjectRef)}`}>Read the report</Link>
                </p>
              )}
              {byAi(r) && r.details[0]?.name === "requirement" && (
                <AiReasons assessmentId={encodeId(task.assessmentId)} requirementId={r.details[0].value} />
              )}
              <State detail={r} />
              <Decide key={task.etag} detail={r} done={reload} />
            </>
          );
        }}
      </Load>
    </>
  );
}

/** Both opinions of the AI with their passages, for people who may read the evidence. */
function AiReasons({ assessmentId, requirementId }: { assessmentId: string; requirementId: string }) {
  const reads = may(useMembership(), "getEvidenceContent");
  return <AiOpinions of={useAiResults(assessmentId, requirementId, reads)} />;
}

const UNKNOWN = "Somebody who is no longer known";
const opinion = (r: Detail) => r.details.find((d) => d.name === "ai_opinion")?.value;
/** Nothing confirmed what the AI concluded: whoever approves it says why. Core asks for it as well. */
const unconfirmed = (r: Detail) => opinion(r) === "no_opinion" || (byAi(r) && opinion(r) === "disagree");
const byAi = (r: Detail) => r.details.some((d) => d.name === "source" && d.value === "ai");

function State({ detail: r }: { detail: Detail }) {
  if (r.decision !== null) {
    return (
      <div className="panel">
        <h2>{label(r.decision)}</h2>
        {r.comment !== null && <p className="written">{r.comment}</p>}
        <p className="hint">
          {r.decidedBy ?? UNKNOWN}, {r.decidedAt !== null && new Date(r.decidedAt).toLocaleString()}
        </p>
        <Changes detail={r} />
      </div>
    );
  }
  return <Changes detail={r} />;
}

/** Every request for changes; before Core kept them all there was only the last comment. */
function Changes({ detail: r }: { detail: Detail }) {
  if (r.requestedChanges.length === 0 && (r.comment === null || r.decision !== null)) return null;
  return (
    <div className="warning">
      <p>
        <strong>A reviewer asked for changes:</strong>
      </p>
      {r.requestedChanges.length === 0 && <p className="written">{r.comment}</p>}
      {r.requestedChanges.map((c) => (
        <div key={c.writtenAt}>
          <p className="written">{c.text}</p>
          <p className="hint">
            {c.writtenBy ?? UNKNOWN}, {new Date(c.writtenAt).toLocaleString()}
          </p>
        </div>
      ))}
    </div>
  );
}

const CHOICES = [
  { value: "approve", text: "Approve", statement: "I approve this." },
  { value: "reject", text: "Reject", statement: "I reject this." },
  { value: "request_changes", text: "Ask for changes", statement: "I ask for changes before a decision." },
];

function Decide({ detail: r, done }: { detail: Detail; done: (text: string) => void }) {
  const { task } = r;
  const [decision, setDecision] = useState("");
  const [comment, setComment] = useState("");
  const path = `/reviews/${encodeId(task.reviewId)}`;
  const take = useSubmit(
    `${path}/assignment`,
    () => {
      done("The review is yours now. Nobody else can decide it.");
    },
    { etag: task.etag },
  );
  if (task.status !== "open" && task.status !== "assigned") {
    return r.decision === null ? <p>This review was closed without a decision, for example after a new proposal.</p> : null;
  }
  if (r.refusal !== null) return <p>{known(r.refusal)}</p>;
  if (task.status === "assigned" && !r.assignedToMe) return <p>A colleague has taken this review.</p>;
  // Nobody approves what the page cannot show.
  if (r.title === null && r.details.length === 0) return <p>This review cannot be shown, so it cannot be decided here.</p>;
  const choice = CHOICES.find((c) => c.value === decision);
  return (
    <>
      {task.status === "open" && (
        <p>
          <button
            type="button"
            aria-disabled={take.busy}
            onClick={() => void (take.busy || take.submit({ assigneeUserId: r.myUserId }))}
          >
            Take this review
          </button>{" "}
          <span className="hint">Optional: colleagues then see that you are on it.</span>
        </p>
      )}
      {take.error && <Failure error={take.error} />}
      <PasskeyForm
        title="Your decision"
        statement={choice?.statement ?? "Choose a decision first."}
        path={`${path}/decision`}
        body={{ decision, ...(comment.trim() !== "" && { rationale: comment.trim() }) }}
        terms={{
          etag: task.etag,
          approval: { action: "decideReview", resourceType: "review_task", resourceId: task.reviewId },
        }}
        onDone={() => {
          done("Your decision was saved.");
        }}
      >
        <fieldset>
          <legend>Decision</legend>
          {CHOICES.map((c) => (
            <label key={c.value} className="choice">
              <input
                type="radio"
                name="decision"
                required
                checked={decision === c.value}
                onChange={() => {
                  setDecision(c.value);
                }}
              />
              {c.text}
            </label>
          ))}
        </fieldset>
        {unconfirmed(r) && (
          <p className="warning">
            {opinion(r) === "disagree"
              ? "The second opinion of the AI disagrees with this conclusion."
              : "The AI gave no second opinion on its conclusion."}{" "}
            Read the evidence yourself. If you approve, write down what
            your approval rests on.
          </p>
        )}
        <TextArea label="Comment" required={decision !== "approve" || unconfirmed(r)} value={comment} onChange={setComment} />
      </PasskeyForm>
    </>
  );
}
