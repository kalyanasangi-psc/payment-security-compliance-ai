import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit, type Loaded } from "../api/hooks";
import { encodeId } from "../screens/ids";
import { label } from "./labels";
import { Failure, Load } from "./parts";

export type AiResult = Schemas["AiResultList"]["items"][number];
type Mode = "off" | "simulated" | "real" | "asking" | "unknown";

const AiContext = createContext<Mode>("asking");

/** Which AI runs here. Asked once per page load, as it changes only with a new start of Core. */
export function AiProvider({ children }: { children: ReactNode }) {
  const status = useLoad<{ mode: "off" | "simulated" | "real" }>("/ai-status");
  const mode = status.status === "ready" ? status.data.mode : status.status === "failed" ? "unknown" : "asking";
  return <AiContext value={mode}>{children}</AiContext>;
}

export function useAi() {
  const mode = useContext(AiContext);
  return { mode, on: mode === "simulated" || mode === "real" };
}

/** On every page, so that nobody enters real data while it could go to a provider. */
export function AiNotice() {
  const { mode } = useAi();
  if (mode !== "real" && mode !== "unknown") return null;
  return (
    <p className="warning notice">
      <strong>{mode === "real" ? "AI is on" : "It is not known whether AI is on"}. Use invented data only.</strong>
    </p>
  );
}

/** What the AI said about a requirement. It is written by an AI, and shown as plain text only. */
export function useAiResults(
  assessmentId: string,
  requirementId: string,
  allowed = true,
): Loaded<Schemas["AiResultList"]> {
  return useLoad(
    `/assessments/${assessmentId}/requirements/${encodeId(requirementId)}/ai-results`,
    allowed ? undefined : nothing,
  );
}
const nothing = () => Promise.resolve({ items: [] });

export function Quote({ text, page }: { text: string; page: number }) {
  return (
    <blockquote className="written">
      {text}
      <span className="hint"> (page {page})</span>
    </blockquote>
  );
}

function Quotes({ of, names }: { of: { evidenceId: string; quote: string; page: number }[]; names: Record<string, string> }) {
  if (of.length === 0) return <p className="hint">It quoted no evidence.</p>;
  return (
    <>
      <p className="hint">Passages it relies on:</p>
      {of.map((q) => (
        <div key={`${q.evidenceId} ${q.quote}`}>
          <Quote text={q.quote} page={q.page} />
          {names[q.evidenceId] !== undefined && <p className="hint">{names[q.evidenceId]}</p>}
        </div>
      ))}
    </>
  );
}

const PROCEDURES: Record<string, string> = { met: "met", not_met: "not met", not_shown: "not shown by the evidence", not_judged: "not judged" };

function Procedures({ of, names }: {
  of: { procedureId: string; result: string; reason: string; evidenceIds: string[] }[];
  names: Record<string, string>;
}) {
  if (of.length === 0) return null;
  return (
    <>
      <p className="hint">Testing procedure by testing procedure:</p>
      <ul>
        {of.map((p) => (
          <li key={p.procedureId}>
            {p.procedureId}: <strong>{PROCEDURES[p.result]}</strong>. <span className="written">{p.reason}</span>
            {p.evidenceIds.length > 0 && (
              <span className="hint"> Evidence: {p.evidenceIds.map((e) => names[e] ?? "see the requirement").join(", ")}</span>
            )}
          </li>
        ))}
      </ul>
    </>
  );
}

const Outdated = () => (
  <p className="warning">The evidence was replaced after the AI read it. This is about the earlier version.</p>
);

const OPINIONS: Record<string, string> = {
  agree: "It agrees with the result",
  disagree: "It disagrees with the result",
  insufficient: "It could not judge the result",
};

/** The AI's judgement and its second opinion, each with the passages it relies on. */
export function AiOpinions({ of, names = {} }: { of: Loaded<Schemas["AiResultList"]>; names?: Record<string, string> }) {
  return (
    <Load of={of}>
      {({ items }) => {
        const judgement = items.find((i) => i.kind === "judgement");
        const second = items.find((i) => i.kind === "second_opinion");
        if (!judgement && !second) return null;
        return (
          <section className="panel ai" aria-labelledby="ai-opinions">
            <h2 id="ai-opinions">What the AI says</h2>
            <p>Written by an AI. It can be wrong, and it counts for nothing until a person has decided.</p>
            {judgement && (
              <>
                <h3>Judgement: {label(judgement.content.proposedStatus ?? "")}</h3>
                {judgement.content.resultingValue !== judgement.content.proposedStatus && (
                  <p>After the platform&rsquo;s rules: {label(judgement.content.resultingValue ?? "")}</p>
                )}
                <p className="written">{judgement.content.rationale}</p>
                <Procedures of={judgement.content.procedures ?? []} names={names} />
                <Quotes of={judgement.content.quotes ?? []} names={names} />
                {(judgement.content.guidance ?? []).length > 0 && (
                  <p className="hint">
                    Guidance of the compliance pack it used (explains the requirement, is no evidence):{" "}
                    {judgement.content.guidance?.map((g) => `${g.documentTitle} ${g.documentVersion}, “${g.heading}”`).join("; ")}
                  </p>
                )}
                {!judgement.current && <Outdated />}
                <p className="hint">{when(judgement)}</p>
              </>
            )}
            {second && (
              <>
                <h3>Second opinion</h3>
                <p>
                  {OPINIONS[second.content.outcome ?? ""]}: {label(second.content.finding ?? "")}
                </p>
                <p className="written">{second.content.reasons}</p>
                <Quotes of={second.content.quotes ?? []} names={names} />
                {!second.current && <Outdated />}
                <p className="hint">{when(second)} It does not replace an independent check by a person.</p>
              </>
            )}
          </section>
        );
      }}
    </Load>
  );
}

/** What the AI would collect and test. Remarks: nothing is planned, asked for or started by them. */
export function AiPlan({ items }: { items: AiResult[] }) {
  const evidence = items.find((i) => i.kind === "evidence_plan")?.content.items ?? [];
  const tests = items.find((i) => i.kind === "test_plan")?.content.tests ?? [];
  if (evidence.length === 0 && tests.length === 0) return null;
  return (
    <section className="panel ai" aria-labelledby="ai-plan">
      <h2 id="ai-plan">What the AI would collect and test</h2>
      <p>Written by an AI on {new Date(items.find((i) => i.kind.endsWith("_plan"))?.createdAt ?? "").toLocaleString()}. It plans nothing, asks nobody and starts no test.</p>
      <ul>
        {evidence.map((e) => (
          <li key={e.definitionId}>
            Evidence {e.definitionId}
            {e.components.length > 0 && ` from ${e.components.join(", ")}`}. <span className="written">{e.reason}</span>
          </li>
        ))}
        {tests.map((t) => (
          <li key={t.testId}>
            Test {t.testId}
            {!t.needed && " (the standard does not ask for it here)"}
            {!t.available && " (cannot be done with this product)"}. <span className="written">{t.reason}</span>
          </li>
        ))}
      </ul>
    </section>
  );
}

const when = (r: AiResult) =>
  `${new Date(r.createdAt).toLocaleString()}, in a run ${r.startedByMe ? "you started; somebody else has to accept it" : "a colleague started"}.`;

/** Sets a suggestion aside for everybody. */
export function RejectSuggestion({ suggestion, done }: { suggestion: AiResult; done: () => void }) {
  const { submit, busy, error } = useSubmit(`/ai-suggestions/${encodeId(suggestion.suggestionId)}/reject`, done);
  return (
    <>
      <button type="button" aria-disabled={busy} onClick={() => void (busy || submit({}))}>
        Reject
      </button>
      {error && <Failure error={error} />}
    </>
  );
}

/** Loads again every few seconds while something is going on. */
export function usePolling(reload: (() => void) | undefined, milliseconds = 3000) {
  useEffect(() => {
    if (!reload) return undefined;
    const timer = setInterval(reload, milliseconds);
    return () => {
      clearInterval(timer);
    };
  }, [reload, milliseconds]);
}

/** Starts a run of the AI. */
export function StartRun(props: {
  assessmentId: string;
  graph: "validation_gaps" | "verification" | "discovery" | "scoping_applicability";
  requirementId?: string;
  text: string;
  done: () => void;
}) {
  const [started, setStarted] = useState(false);
  const { submit, busy, error } = useSubmit(`/assessments/${props.assessmentId}/agent-runs`, () => {
    setStarted(true);
    props.done();
  });
  return (
    <>
      <p>
        <button
          type="button"
          className="primary"
          aria-disabled={busy}
          onClick={() => {
            setStarted(false);
            if (!busy) {
              void submit({ graph: props.graph, ...(props.requirementId !== undefined && { requirementId: props.requirementId }) });
            }
          }}
        >
          {props.text}
        </button>
      </p>
      <p role="status">{started && "The AI has started."}</p>
      {error && <Failure error={error} />}
    </>
  );
}
