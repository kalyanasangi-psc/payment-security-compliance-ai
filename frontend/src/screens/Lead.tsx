import type { ReactNode } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { usePolling } from "../ui/ai";
import { Failure, Load, OnlyFor } from "../ui/parts";
import { encodeId } from "./ids";

type State = Schemas["AiLead"];

/** What it waits for, in words, and where a person goes on. */
const WAITS: Record<string, { text: ReactNode; to?: string; go?: string }> = {
  ai_working: { text: "The AI is working. Nothing to do for you." },
  limit_reached: {
    text: "As many AI runs as allowed are working at the same time. It goes on by itself when one has ended.",
  },
  money_limit: {
    text: "The money for the AI is used up, for this month or for this assessment. It is tried again by itself every half hour; a new month or a higher limit lets it go on.",
  },
  ai_unavailable: { text: "The AI cannot be reached at the moment. It is tried again by itself." },
  ai_keeps_failing: {
    text: "The AI stopped several times in a row, so it is not started again by itself. Look at the runs below. Switching off and on again starts it anew.",
  },
  retrying: { text: "The last step did not work. It is tried again by itself." },
  other_run: { text: "An AI run that a colleague started waits for that colleague. They continue or stop it below." },
  conditions: { text: "The next step needs something from a person first:", to: "..", go: "Go to the overview" },
  discovery: {
    text: "Please confirm the facts about your product, then start the next step on the overview.",
    to: "../facts",
    go: "Go to the facts",
  },
  evidence: {
    text: "The evidence has been asked for. It goes on when each request is answered: with evidence, or as blocked with a reason.",
    to: "../requests",
    go: "Go to the evidence requests",
  },
  reviews: { text: "Decisions of a person are waiting.", to: "/reviews", go: "Go to the reviews" },
  unassessed: {
    text: "The AI could not judge some requirements. A person gives their result; they are listed here.",
  },
  gaps_open: {
    text: "Gaps are open. Plan measures for them, or go on to the report on the overview.",
    to: "../gaps",
    go: "Go to the gaps",
  },
  remediation: { text: "Measures are being carried out. When they are done, check again on the overview.", to: "..", go: "Go to the overview" },
  final_review: { text: "Everything is prepared. The last decision is made by a person.", to: "..", go: "Go to the overview" },
  rights_missing: {
    text: "Whoever switched this on may no longer do these steps. A compliance manager can take it over.",
  },
  ended: { text: "This version is closed. There is nothing more to do." },
};

const REASONS: Record<State["progress"]["forPerson"][number]["reason"], string> = {
  ai_asked: "the AI found that a person has to judge it",
  not_finished: "the AI came to no result in two tries",
  person_open: "a person left the result open",
  rejected: "a person did not accept the AI's conclusion",
};

/** AI-led: a person switches on that the next step starts by itself whenever nothing waits for a person. */
export function Lead({ assessmentId, open }: { assessmentId: string; open: boolean }) {
  const path = `/assessments/${assessmentId}/ai-lead`;
  const state = useLoad<State>(path);
  const led = state.status === "ready" && state.data.led;
  usePolling(led ? state.reload : undefined, 5000);
  return (
    <section aria-labelledby="lead">
      <h2 id="lead">Let the AI lead</h2>
      <p>
        The assessment then goes from step to step by itself. The AI reads, asks for evidence, suggests results and checks
        its own conclusions a second time. It stops wherever a person has to decide: what is in scope, what does not apply,
        permission for tests, every result, and the end of the assessment.
      </p>
      <Load of={state}>{(now) => <Switch now={now} path={path} open={open} changed={state.reload} />}</Load>
    </section>
  );
}

function Switch({ now, path, open, changed }: { now: State; path: string; open: boolean; changed: () => void }) {
  const mine = may(useMembership(), "setAiLead");
  const change = useSubmit(path, changed);
  const press = (led: boolean) => () => void (change.busy || change.submit({ led }));
  return (
    <>
      {now.led ? (
        <>
          <p>
            <strong>On</strong>
            {now.since !== null && <> since {new Date(now.since).toLocaleString()}</>}, in the name of{" "}
            {now.ledByMe ? "you" : "a colleague"}.
          </p>
          <Waiting now={now} />
        </>
      ) : (
        <p>
          <strong>Off.</strong> Every step is started by a person.
        </p>
      )}
      <Progress of={now.progress} />
      {open && !now.led && !now.available && <p>It cannot be switched on: no AI service is connected.</p>}
      {!mine && open && !now.led && now.available && <OnlyFor action="setAiLead" what="switch this on" />}
      {mine && open && !now.led && now.available && (
        <>
          <p className="hint">It works in your name, so you cannot accept its results yourself. A colleague has to.</p>
          <button type="button" aria-disabled={change.busy} onClick={press(true)}>
            Switch on
          </button>
        </>
      )}
      {mine && open && now.led && !now.ledByMe && now.available && (
        <>
          <button type="button" aria-disabled={change.busy} onClick={press(true)}>
            Take over in my name
          </button>{" "}
        </>
      )}
      {mine && now.led && (
        <button type="button" aria-disabled={change.busy} onClick={press(false)}>
          Switch off
        </button>
      )}
      {mine && now.led && <p className="hint">A run that is working then still finishes its part. You can stop it below.</p>}
      {change.error && <Failure error={change.error} />}
    </>
  );
}

function Waiting({ now }: { now: State }) {
  if (now.waiting === null) return <p role="status">It starts in a moment.</p>;
  const known = WAITS[now.waiting];
  return (
    <div role="status">
      <p>{known?.text ?? "It waits for a person."}</p>
      {now.messages.length > 0 && (
        <ul>
          {now.messages.map((m) => (
            <li key={m}>{m}</li>
          ))}
        </ul>
      )}
      {known?.to !== undefined && (
        <p>
          <Link to={known.to}>{known.go}</Link>
        </p>
      )}
    </div>
  );
}

/** Every requirement is in exactly one of the numbers. */
function Progress({ of }: { of: State["progress"] }) {
  const rows: [string, number][] = [
    ["Judged by the AI or a person", of.judged],
    ["Left to a person", of.leftToPerson],
    ["Not looked at yet", of.waiting],
    ["Not decided whether it applies", of.undetermined],
    ["Does not apply", of.notApplicable],
  ];
  return (
    <>
      <h3>Requirements</h3>
      <dl>
        {rows.map(([name, count]) => (
          <div key={name}>
            <dt>{name}</dt>
            <dd>{count}</dd>
          </div>
        ))}
        <div>
          <dt>All together</dt>
          <dd>{of.total}</dd>
        </div>
      </dl>
      {of.forPerson.length > 0 && (
        <details>
          <summary>Left to a person ({of.forPerson.length})</summary>
          <ul>
            {of.forPerson.map((r) => (
              <li key={r.requirementId}>
                <Link to={`../requirements/${encodeId(r.requirementId)}`}>{r.requirementId}</Link>: {REASONS[r.reason]}
              </li>
            ))}
          </ul>
        </details>
      )}
      {of.withoutOpinion.length > 0 && (
        <details>
          <summary>Without a second opinion ({of.withoutOpinion.length})</summary>
          <p>Two tries gave none. Look at these results yourself with special care.</p>
          <ul>
            {of.withoutOpinion.map((r) => (
              <li key={r}>
                <Link to={`../requirements/${encodeId(r)}`}>{r}</Link>
              </li>
            ))}
          </ul>
        </details>
      )}
    </>
  );
}
