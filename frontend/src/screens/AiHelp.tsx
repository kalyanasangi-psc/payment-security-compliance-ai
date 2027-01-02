import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { StartRun, useAi, usePolling } from "../ui/ai";
import { Failure, Load, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { Lead } from "./Lead";

type Run = Schemas["AgentRunList"]["items"][number];

const STATES: Record<Run["run"]["status"], string> = {
  running: "Working",
  interrupted: "Waiting: its open points need a person",
  completed: "Finished",
  cancelled: "Stopped",
  failed: "Ended early; not everything was read",
};
const KINDS: Record<string, string> = {
  validation_gaps: "Read the evidence and suggest results",
  verification: "Second opinion",
  discovery: "Read the chat and ask what is missing",
  scoping_applicability: "Propose scope and applicability",
};
const DOLLARS = new Intl.NumberFormat("en", { style: "currency", currency: "USD", minimumFractionDigits: 2, maximumFractionDigits: 4 });
export const dollars = (micros: number) => DOLLARS.format(micros / 1_000_000);

/** Starts the AI on this assessment and shows what it did, what it cost and what a person has to do. */
export function AiHelp() {
  const id = encodeId(useParams().assessmentId);
  const membership = useMembership();
  const { mode, on } = useAi();
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  const runs = useLoad<Schemas["AgentRunList"]>(`/assessments/${id}/agent-runs`);
  const working = runs.status === "ready" && runs.data.items.some((r) => r.run.status === "running");
  usePolling(working ? runs.reload : undefined);
  const open = assessment.status === "ready" && !assessment.data.immutable;
  return (
    <>
      <ScreenTitle>AI help</ScreenTitle>
      <p>
        The AI reads the evidence of every applicable requirement. It suggests answers with the passage that shows
        them, a result, and a measure for each gap. Nothing of it counts until a person has checked and accepted it.
      </p>
      {mode === "simulated" && (
        <p className="warning">
          This is a simulated AI for trying out the steps. Its answers mean nothing, and it costs nothing.
        </p>
      )}
      {!on && <p>The AI is switched off here.</p>}
      {may(membership, "getAiLead") && <Lead assessmentId={id} open={on && open} />}
      {on && open && may(membership, "startAgentRun") && !working && (
        <>
          <p className="hint">Whoever starts the AI cannot accept its results. Ask a colleague to start it if you want to decide.</p>
          <StartRun assessmentId={id} graph="validation_gaps" text="Let the AI read the evidence" done={runs.reload} />
        </>
      )}
      <Load of={runs}>
        {({ items }) =>
          items.length === 0 ? (
            <p>The AI has not been used for this assessment yet.</p>
          ) : (
            <>
              <h2>Runs</h2>
              <p>
                Cost of these runs: <strong>{dollars(items.reduce((sum, r) => sum + r.costMicros, 0))}</strong>
              </p>
              <ul className="entries">
                {items.map((r) => (
                  <RunEntry key={r.run.runId} item={r} assessmentId={id} open={on && open} changed={runs.reload} />
                ))}
              </ul>
            </>
          )
        }
      </Load>
      <p role="status" className="hint">
        {working ? "The AI is working. This page refreshes itself." : ""}
      </p>
    </>
  );
}

function RunEntry({ item, assessmentId, open, changed }: {
  item: Run;
  assessmentId: string;
  open: boolean;
  changed: () => void;
}) {
  const { run } = item;
  const membership = useMembership();
  const path = `/assessments/${assessmentId}/agent-runs/${encodeId(run.runId)}`;
  const stop = useSubmit(`${path}/cancel`, changed);
  // A refusal can end the run (GRAPH_VERSION_CHANGED), so the list is loaded again either way.
  const resume = useSubmit(`${path}/resume`, () => undefined);
  const ended = run.endedAt !== null;
  const unreviewed = run.unreviewedRequirements ?? [];
  const about = `${KINDS[run.graph] ?? run.graph}, ${new Date(run.createdAt).toLocaleString()}`;
  return (
    <li>
      <p>
        <strong>{KINDS[run.graph] ?? run.graph}</strong>
        {run.requirementId !== null && <> for {run.requirementId}</>}: {STATES[run.status]}
      </p>
      <p className="hint">
        Started {item.startedByMe ? "by you" : "by a colleague"} on {new Date(run.createdAt).toLocaleString()};{" "}
        {item.modelCalls} {item.modelCalls === 1 ? "question" : "questions"} to the AI, {dollars(item.costMicros)}
      </p>
      {item.openSuggestions > 0 && (
        <p>
          {item.openSuggestions} {item.openSuggestions === 1 ? "suggestion waits" : "suggestions wait"} for a person. They
          are at the evidence and the gaps of each requirement.
        </p>
      )}
      {unreviewed.length > 0 && (
        <p>
          The AI could not deal with these, so a person has to:{" "}
          {unreviewed.map((r, i) => (
            <span key={r}>
              {i > 0 && ", "}
              <Link to={`../requirements/${encodeId(r)}`}>{r}</Link>
            </span>
          ))}
        </p>
      )}
      {open && run.status === "interrupted" && item.startedByMe && may(membership, "startAgentRun") && (
        <>
          <button type="button" aria-label={`Continue: ${about}`} aria-disabled={resume.busy} onClick={() => void (resume.busy || resume.submit({}).then(changed))}>
            Continue
          </button>{" "}
        </>
      )}
      {!ended && may(membership, "cancelAgentRun") && (
        <button type="button" aria-label={`Stop: ${about}`} aria-disabled={stop.busy} onClick={() => void (stop.busy || stop.submit({}))}>
          Stop
        </button>
      )}
      {resume.error && <Failure error={resume.error} />}
      {stop.error && <Failure error={stop.error} />}
    </li>
  );
}
