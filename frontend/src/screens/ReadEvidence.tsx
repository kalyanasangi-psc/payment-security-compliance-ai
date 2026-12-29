import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { Quote, RejectSuggestion, useAiResults, type AiResult } from "../ui/ai";
import { age } from "../ui/age";
import { label } from "../ui/labels";
import { Choices, DateField, Failure, Load, NumberField, ScreenTitle, SelectField } from "../ui/parts";
import { answers, recordedBy } from "./Conclusion";
import { encodeId } from "./ids";

type Evidence = Schemas["RequirementEvidence"];
type Definition = Evidence["definitions"][number];
type Item = Evidence["items"][number];

/** The text of a piece of evidence beside the questions of the compliance pack about it. */
export function ReadEvidence() {
  const params = useParams();
  const id = encodeId(params.assessmentId);
  const evidence = useLoad<Evidence>(`/assessments/${id}/requirements/${encodeId(params.requirementId)}/evidence`);
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  const records = may(useMembership(), "recordEvidenceFacts");
  const suggested = useAiResults(id, params.requirementId ?? "");
  const suggestions =
    suggested.status === "ready"
      ? suggested.data.items.filter((s) => s.kind === "answers" && s.evidenceId === params.evidenceId)
      : [];
  const [page, setPage] = useState(1);
  const [saved, setSaved] = useState<string[]>();
  return (
    <>
      <ScreenTitle>{`Evidence for ${params.requirementId ?? ""}`}</ScreenTitle>
      <p>
        <Link to="../.." relative="path">
          Back to the requirement
        </Link>
      </p>
      <Load of={evidence}>
        {(e) => {
          const item = e.items.find((i) => i.evidenceId === params.evidenceId);
          if (!item) return <p>This file does not belong to the requirement, or there is a newer one.</p>;
          const asked = e.definitions.filter((d) => d.questions.length > 0);
          return (
            <>
              <p>
                <strong>{item.fileName}</strong>{" "}
                <span className="hint">
                  {label(item.trustLevel)}, {new Date(item.acceptedAt).toLocaleDateString()} ({age(item.acceptedAt)})
                </span>
              </p>
              <Text evidenceId={item.evidenceId} page={page} setPage={setPage} />
              <h2>What it shows</h2>
              <div role="status">
                {saved && <p>Your answers are saved.</p>}
                {saved && saved.length > 0 && (
                  <p>{saved.join(", ")}: the evidence has to be judged again, because the answers are new.</p>
                )}
              </div>
              {item.readings.map((r) => (
                <div key={r.definitionId}>
                  {answers(r, e.definitions).map((text) => (
                    <p key={text}>{text}</p>
                  ))}
                  <p className="hint">
                    Recorded by {recordedBy(r)} on {new Date(r.recordedAt).toLocaleDateString()}; evidence from{" "}
                    {new Date(r.evidenceDate).toLocaleDateString()};{" "}
                    {r.procedureTypes.map((p) => label(p).toLowerCase()).join(", ")}
                  </p>
                </div>
              ))}
              {suggested.status === "failed" && <Failure error={suggested.error} retry={suggested.reload} />}
              {asked.length === 0 ? (
                <p>This version of the compliance pack has no questions about it, so nothing can be recorded.</p>
              ) : !records ? (
                item.readings.length === 0 && <p>An assessor records what the evidence shows.</p>
              ) : item.contributedByMe ? (
                <p>You contributed this evidence. Somebody else has to record what it shows.</p>
              ) : (
                assessment.status === "ready" &&
                !assessment.data.immutable &&
                asked.map((d) => (
                  <Questions
                    key={`${d.definitionId} ${String(item.readings.length)} ${item.readings[0]?.recordedAt ?? ""}`}
                    definition={d}
                    item={item}
                    suggestion={suggestions.find(
                      (s) => s.definitionId === d.definitionId && s.evidenceVersion === item.evidenceVersion,
                    )}
                    suggestionGone={suggested.reload}
                    show={setPage}
                    done={(reopened) => {
                      setSaved(reopened);
                      suggested.reload();
                      if (evidence.status === "ready") evidence.reload();
                    }}
                  />
                ))
              )}
            </>
          );
        }}
      </Load>
    </>
  );
}

/** Text from an uploaded file: shown as it is, never as links, pictures or formatting. */
export function Text({ evidenceId, page, setPage }: { evidenceId: string; page: number; setPage: (page: number) => void }) {
  const content = useLoad<Schemas["EvidenceContent"]>(
    `/evidence/records/${encodeId(evidenceId)}/content?page=${String(page)}`,
  );
  return (
    <Load of={content}>
      {(c) => (
        <>
          <pre className="document" tabIndex={0} role="region" aria-label="Text of the file">
            {c.text === "" ? "The file has no text." : c.text}
          </pre>
          {c.pages > 1 && (
            <p>
              <button
                type="button"
                aria-disabled={page === 1}
                onClick={() => {
                  setPage(Math.max(1, page - 1));
                }}
              >
                Previous page
              </button>{" "}
              <span role="status">
                Page {c.page} of {c.pages}
              </span>{" "}
              <button
                type="button"
                aria-disabled={page === c.pages}
                onClick={() => {
                  setPage(Math.min(c.pages, page + 1));
                }}
              >
                Next page
              </button>
            </p>
          )}
        </>
      )}
    </Load>
  );
}

const WAYS = ["document_review", "configuration_evidence"].map((v) => ({
  value: v,
  text: v === "document_review" ? "I read the document" : "I checked a configuration in it",
}));
const YES_NO = [
  { value: "true", text: "Yes" },
  { value: "false", text: "No" },
];

function Questions({ definition, item, suggestion, suggestionGone, show, done }: {
  definition: Definition;
  item: Item;
  suggestion: AiResult | undefined;
  suggestionGone: () => void;
  show: (page: number) => void;
  done: (reopened: string[]) => void;
}) {
  const [given, setGiven] = useState<Record<string, string>>({});
  const [date, setDate] = useState("");
  const [ways, setWays] = useState<string[]>([]);
  const [incomplete, setIncomplete] = useState(false);
  const [takenOver, setTakenOver] = useState<string>();
  const { submit, busy, error } = useSubmit<{ reopened: string[] }>(
    `/evidence/records/${encodeId(item.evidenceId)}/readings`,
    (result) => {
      done(result.reopened);
    },
  );
  const give = (fact: string) => (value: string) => {
    setGiven({ ...given, [fact]: value });
  };
  return (
    <form
      className="panel"
      aria-label={definition.title}
      onSubmit={(e) => {
        e.preventDefault();
        setIncomplete(ways.length === 0);
        if (busy || ways.length === 0) return;
        void submit({
          evidenceVersion: item.evidenceVersion,
          definitionId: definition.definitionId,
          evidenceDate: date,
          procedureTypes: ways,
          answers: Object.fromEntries(
            definition.questions.map((q) => [
              q.fact,
              q.type === "boolean" ? given[q.fact] === "true" : Number(given[q.fact]),
            ]),
          ),
          ...(takenOver !== undefined && { suggestionId: takenOver }),
        });
      }}
    >
      <h3>{definition.title}</h3>
      {suggestion && (
        <Suggestion
          definition={definition}
          suggestion={suggestion}
          show={show}
          rejected={() => {
            setTakenOver(undefined);
            suggestionGone();
          }}
          takeOver={() => {
            const answered = (suggestion.content.answers ?? []).map((a) => [a.fact, String(a.value)]);
            setGiven({ ...given, ...(Object.fromEntries(answered) as Record<string, string>) });
            if (suggestion.content.evidenceDate) setDate(suggestion.content.evidenceDate.date);
            setTakenOver(suggestion.suggestionId);
          }}
        />
      )}
      <p role="status">
        {takenOver !== undefined && "The answers are filled in. Check them against the text; they count once you save them."}
      </p>
      {item.readings.length > 0 && <p>New answers take the place of the earlier ones.</p>}
      {definition.questions.map((q) =>
        q.type === "boolean" ? (
          <SelectField key={q.fact} label={q.text} value={given[q.fact] ?? ""} options={YES_NO} onChange={give(q.fact)} />
        ) : (
          <NumberField key={q.fact} label={q.text} value={given[q.fact] ?? ""} onChange={give(q.fact)} />
        ),
      )}
      <DateField
        label="Date the evidence is from"
        value={date}
        max={new Date().toISOString().slice(0, 10)}
        onChange={setDate}
      />
      <Choices legend="How you checked it" options={WAYS} chosen={ways} onChange={setWays} />
      {incomplete && (
        <p role="alert" className="failure">
          Say how you checked it.
        </p>
      )}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save the answers
      </button>
    </form>
  );
}

/** What the AI would answer, each with the passage it found; the person still decides. */
function Suggestion(props: {
  definition: Definition;
  suggestion: AiResult;
  show: (page: number) => void;
  takeOver: () => void;
  rejected: () => void;
}) {
  const { suggestion, definition } = props;
  const { answers: suggested = [], evidenceDate } = suggestion.content;
  const words = (value: boolean | number) => (value === true ? "Yes" : value === false ? "No" : String(value));
  const passage = (quote: string, page: number, about: string) => (
    <>
      <Quote text={quote} page={page} />
      <button
        type="button"
        aria-label={`Show page ${String(page)} for: ${about}`}
        onClick={() => {
          props.show(page);
        }}
      >
        Show page {page}
      </button>
    </>
  );
  return (
    <section className="ai" aria-label={`Suggestion of the AI for ${definition.title}`}>
      <h4>Suggested by the AI</h4>
      <p>Written by an AI. It can be wrong: read the passage in the text before you take it over.</p>
      {suggested.map((a) => {
        const question = definition.questions.find((q) => q.fact === a.fact)?.text ?? label(a.fact);
        return (
          <div key={a.fact}>
            <p>
              {question} <strong>{words(a.value)}</strong>
            </p>
            {passage(a.quote, a.page, question)}
          </div>
        );
      })}
      {evidenceDate && (
        <div>
          <p>
            Date the evidence is from: <strong>{new Date(evidenceDate.date).toLocaleDateString()}</strong>
          </p>
          {passage(evidenceDate.quote, evidenceDate.page, "date the evidence is from")}
        </div>
      )}
      <p>
        <button type="button" onClick={props.takeOver}>
          Take over
        </button>{" "}
      </p>
      <RejectSuggestion suggestion={suggestion} done={props.rejected} />
    </section>
  );
}
