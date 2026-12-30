import { useEffect, useId, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit, type Loaded } from "../api/hooks";
import { may, useMembership } from "../session";
import { StartRun, useAi, usePolling } from "../ui/ai";
import { Failure, Load, NumberField, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";

type Facts = Schemas["CustomerFacts"];
type Fact = Schemas["CustomerFact"];
type Chat = Schemas["Chat"];
type Value = boolean | number | null;

const STATES: Record<Fact["state"], string> = {
  missing: "Nobody has answered this yet",
  to_confirm: "The AI read this. Please check it",
  confirmed: "Confirmed",
  unknown: "Not known",
  contradiction: "The answers contradict each other. Please say which one is right",
};
const SCOPE: Record<Facts["components"][number]["scopeResult"], string> = {
  in_scope: "By the confirmed facts, the rules put it in scope.",
  investigate: "By the confirmed facts, it may be out of scope. A person has to approve that.",
  undetermined: "Its scope is open until its questions are answered.",
};
const say = (value: Value) => (value === true ? "Yes" : value === false ? "No" : value === null ? "Not known" : String(value));
const PROPOSING = ["scoping", "scope_review", "applicability"];

/** What is known about the environment, who said it, and the chat that helps to complete it. */
export function Facts() {
  const id = encodeId(useParams().assessmentId);
  const membership = useMembership();
  const { on } = useAi();
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  const facts = useLoad<Facts>(`/assessments/${id}/facts`);
  const open = assessment.status === "ready" && !assessment.data.immutable;
  const answers = open && may(membership, "recordCustomerFact");
  return (
    <>
      <ScreenTitle>Facts about the environment</ScreenTitle>
      <p>
        The rules for scope and applicability need these facts. Only what a person has confirmed counts, and a missing
        answer never leaves anything out.
      </p>
      {answers && (
        <p className="hint">Whoever answers cannot approve what follows from the answer. A colleague has to do that.</p>
      )}
      {assessment.status === "failed" && <Failure error={assessment.error} retry={assessment.reload} />}
      <Load of={facts}>
        {(data) => <Answers id={id} facts={data} answers={answers} changed={facts.reload} />}
      </Load>
      {on && !membership?.singleAssessments && <ChatSection id={id} open={open} changed={facts.reload} />}
      {on && open && may(membership, "startAgentRun") && (
        <section aria-labelledby="propose">
          <h2 id="propose">Scope and applicability</h2>
          {PROPOSING.includes(assessment.data.lifecycleState) ? (
            <>
              <p>
                The rules calculate the result from the confirmed facts, and the AI writes the reason. You find the
                proposals on <Link to="../scope">the scope page</Link> and in{" "}
                <Link to="../requirements">the list of requirements</Link>. What is left out still needs an approval.
              </p>
              <StartRun
                assessmentId={id}
                graph="scoping_applicability"
                text="Let the AI propose scope and applicability"
                done={() => undefined}
              />
            </>
          ) : (
            <p className="hint">The AI can propose these while the assessment is in “Scoping”, “Scope review” or “Applicability”.</p>
          )}
        </section>
      )}
    </>
  );
}

function Answers({ id, facts, answers, changed }: { id: string; facts: Facts; answers: boolean; changed: () => void }) {
  if (facts.environment.length === 0 && facts.componentsQuestion === null) {
    return <p>The compliance pack of this assessment asks for no facts.</p>;
  }
  return (
    <>
      <section aria-labelledby="environment">
        <h2 id="environment">The environment</h2>
        <ul className="entries">
          {facts.environment.map((f) => (
            <FactEntry key={f.fact} id={id} fact={f} answers={answers} changed={changed} />
          ))}
        </ul>
      </section>
      {facts.componentsQuestion !== null && (
        <section aria-labelledby="components">
          <h2 id="components">Its components</h2>
          <p>{facts.componentsQuestion}</p>
          {facts.components.length === 0 && <p>No component has been named yet.</p>}
          {facts.components.map((c) => (
            <section key={c.component} aria-label={c.component}>
              <h3 className="written">{c.component}</h3>
              <p className="hint">{SCOPE[c.scopeResult]}</p>
              <ul className="entries">
                {c.facts.map((f) => (
                  <FactEntry key={f.fact} id={id} fact={f} component={c.component} answers={answers} changed={changed} />
                ))}
              </ul>
            </section>
          ))}
          {answers && <NewComponent id={id} questions={facts.componentQuestions} changed={changed} />}
        </section>
      )}
    </>
  );
}

function FactEntry(props: { id: string; fact: Fact; component?: string; answers: boolean; changed: () => void }) {
  const { fact, component, answers } = props;
  const [again, setAgain] = useState(false);
  const { submit, busy, error } = useSubmit(`/assessments/${props.id}/facts`, () => {
    setAgain(false);
    props.changed();
  });
  const about = component === undefined ? fact.question : `${fact.question} (${component})`;
  const settled = fact.state === "confirmed" || fact.state === "unknown";
  const give = (value: Value) => {
    if (!busy) void submit({ fact: fact.fact, value, ...(component !== undefined && { component }) });
  };
  return (
    <li>
      <p>
        <strong>{fact.question}</strong>
      </p>
      <p className={fact.state === "contradiction" ? "warning" : undefined}>
        {STATES[fact.state]}
        {fact.state === "confirmed" && `: ${say(fact.value)}`}
      </p>
      {!settled && fact.candidates.map((c) => <Candidate key={`${c.recordedAt} ${String(c.value)}`} of={c} />)}
      {answers && settled && !again && (
        <button
          type="button"
          aria-label={`Change the answer: ${about}`}
          onClick={() => {
            setAgain(true);
          }}
        >
          Change
        </button>
      )}
      {answers && (!settled || again) && <Give about={about} type={fact.type} busy={busy} give={give} />}
      {error && <Failure error={error} />}
    </li>
  );
}

/** One of the answers on the table, with the words it rests on. Text of others, shown as plain text. */
function Candidate({ of }: { of: Fact["candidates"][number] }) {
  const ai = of.label === "ai_inference";
  return (
    <div className={ai ? "ai" : undefined}>
      <p>
        {ai ? "The AI read" : of.recordedByMe ? "You said" : "A colleague said"}: <strong>{say(of.value)}</strong>
      </p>
      {of.quote !== null && <blockquote className="written">{of.quote}</blockquote>}
      {of.evidenceId !== null && (
        <p className="hint">
          From <Link to={`../evidence/${encodeId(of.evidenceId)}`}>this evidence</Link>
          {of.page !== null && `, page ${String(of.page)}`}
        </p>
      )}
      {of.messageId !== null && <p className="hint">From the chat</p>}
    </div>
  );
}

function Give(props: { about: string; type: Fact["type"]; busy: boolean; give: (value: Value) => void }) {
  const [number, setNumber] = useState("");
  const answer = (text: string, value: Value) => (
    <button
      type="button"
      aria-label={`${text}: ${props.about}`}
      aria-disabled={props.busy}
      onClick={() => {
        props.give(value);
      }}
    >
      {text}
    </button>
  );
  if (props.type === "integer") {
    return (
      <form
        onSubmit={(e) => {
          e.preventDefault();
          props.give(Number(number));
        }}
      >
        <NumberField label={`Answer: ${props.about}`} value={number} min={0} onChange={setNumber} />
        <button type="submit" aria-disabled={props.busy}>
          Save
        </button>{" "}
        {answer("I do not know", null)}
      </form>
    );
  }
  return (
    <p>
      {answer("Yes", true)} {answer("No", false)} {answer("I do not know", null)}
    </p>
  );
}

/** A component is known from its first answer on; its other questions then appear in the list. */
function NewComponent({ id, questions, changed }: { id: string; questions: Facts["componentQuestions"]; changed: () => void }) {
  const heading = useId();
  const [name, setName] = useState("");
  const [answer, setAnswer] = useState("");
  const { submit, busy, error } = useSubmit(`/assessments/${id}/facts`, () => {
    setName("");
    setAnswer("");
    changed();
  });
  const question = questions.find((q) => q.type === "boolean");
  if (!question) return null;
  return (
    <form
      className="panel"
      aria-labelledby={heading}
      onSubmit={(e) => {
        e.preventDefault();
        if (busy) return;
        void submit({
          fact: question.fact,
          component: name.trim(),
          value: answer === "unknown" ? null : answer === "yes",
        });
      }}
    >
      <h3 id={heading}>Add a component</h3>
      <TextField label="Name of the component" value={name} maxLength={128} onChange={setName} />
      <SelectField
        label={question.text}
        value={answer}
        options={[
          { value: "yes", text: "Yes" },
          { value: "no", text: "No" },
          { value: "unknown", text: "I do not know" },
        ]}
        onChange={setAnswer}
      />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Add
      </button>
    </form>
  );
}

function ChatSection({ id, open, changed }: { id: string; open: boolean; changed: () => void }) {
  const membership = useMembership();
  const chat = useLoad<Chat>(`/assessments/${id}/chat/messages`);
  const runs = useLoad<Schemas["AgentRunList"]>(`/assessments/${id}/agent-runs`);
  const working =
    runs.status === "ready" && runs.data.items.some((r) => r.run.graph === "discovery" && r.run.status === "running");
  const refresh = () => {
    runs.reload();
    chat.reload();
    changed();
  };
  usePolling(working ? refresh : undefined);
  const { reload } = chat;
  useEffect(() => {
    if (!working) return undefined;
    // What was asked for just before the end may be older than the end.
    return () => {
      reload();
      changed();
    };
  }, [working, reload, changed]);
  return (
    <section aria-labelledby="chat">
      <h2 id="chat">Chat</h2>
      <p>
        Describe the environment in your own words. The AI notes what answers the questions above and asks for what is
        missing. You confirm or correct each note.
      </p>
      <Messages of={chat} />
      <p role="status" className="hint">
        {working ? "The AI is reading. This page refreshes itself." : ""}
      </p>
      {open && may(membership, "postChatMessage") && <Write id={id} sent={refresh} />}
      {open && may(membership, "startAgentRun") && !working && (
        <StartRun assessmentId={id} graph="discovery" text="Let the AI read the evidence and ask" done={refresh} />
      )}
    </section>
  );
}

function Messages({ of }: { of: Loaded<Chat> }) {
  return (
    <Load of={of}>
      {({ messages, more }) =>
        messages.length === 0 ? (
          <p>Nobody has written anything yet.</p>
        ) : (
          <>
            {more && <p className="hint">Earlier messages are not shown.</p>}
            <ol className="entries" aria-label="Messages">
              {messages.map((m) => (
                <li key={m.messageId} className={m.role === "assistant" ? "ai" : undefined}>
                  <p className="hint">
                    {m.role === "assistant" ? "AI" : m.writtenByMe ? "You" : "A colleague"},{" "}
                    {new Date(m.createdAt).toLocaleString()}
                  </p>
                  <p className="written">
                    {m.text ?? "This message cannot be read any more."}
                    {m.component !== null && ` (${m.component})`}
                  </p>
                </li>
              ))}
            </ol>
          </>
        )
      }
    </Load>
  );
}

/** Sends the message and then lets the AI read it. */
function Write({ id, sent }: { id: string; sent: () => void }) {
  const [text, setText] = useState("");
  const [replaced, setReplaced] = useState(false);
  const run = useSubmit(`/assessments/${id}/agent-runs`, sent);
  const { submit, busy, error } = useSubmit<{ dlpOutcome: "clean" | "redacted" }>(
    `/assessments/${id}/chat/messages`,
    (stored) => {
      setText("");
      setReplaced(stored.dlpOutcome === "redacted");
      sent();
      void run.submit({ graph: "discovery" });
    },
  );
  const waits = run.error?.code === "RUN_ALREADY_ACTIVE";
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || run.busy) return;
        setReplaced(false);
        void submit({ text: text.trim() });
      }}
    >
      <TextArea label="Your message" value={text} maxLength={8000} onChange={setText} />
      <p role="status">
        {replaced && "Something looked like card data or a secret. It was replaced before the message was saved. "}
        {waits && "Your message is saved. The AI is still busy with the earlier ones; let it read again when it is done."}
      </p>
      {error && <Failure error={error} />}
      {run.error && !waits && (
        <>
          <p>Your message is saved, but the AI could not be started:</p>
          <Failure error={run.error} />
        </>
      )}
      <button type="submit" className="primary" aria-disabled={busy || run.busy}>
        Send
      </button>
    </form>
  );
}
