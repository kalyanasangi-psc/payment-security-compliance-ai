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
type Collected = Schemas["CollectedAnswers"]["items"][number];

/** The text of a piece of evidence beside the questions of the compliance pack about it. */
export function ReadEvidence() {
  const params = useParams();
  const id = encodeId(params.assessmentId);
  const evidence = useLoad<Evidence>(`/assessments/${id}/requirements/${encodeId(params.requirementId)}/evidence`);
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  const records = may(useMembership(), "recordEvidenceFacts");
  const collected = useLoad<Schemas["CollectedAnswers"]>(
    `/assessments/${id}/requirements/${encodeId(params.requirementId)}/collected-answers`,
  );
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
          const all = e.definitions.filter((d) => d.questions.length > 0 && item.definitionIds.includes(d.definitionId));
          const asked = all.filter((d) => d.acceptableSources.includes(item.source));
          return (
            <>
              <p>
                <strong>{item.fileName}</strong>{" "}
                <span className="hint">
                  {label(item.trustLevel)}, {new Date(item.acceptedAt).toLocaleDateString()} ({age(item.acceptedAt)})
                </span>
              </p>
              {item.shared && (
                <p>
                  From a linked assessment. It was accepted for this standard; the questions below are this standard&apos;s
                  own.
                </p>
              )}
              <Text evidenceId={item.evidenceId} page={page} setPage={setPage} />
              <ScanResults evidenceId={item.evidenceId} />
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
                  {r.collectedAnswers !== null &&
                    Object.entries(r.collectedAnswers).some(([fact, value]) => r.answers[fact] !== value) && (
                      <p className="warning">The platform itself read something else in this file.</p>
                    )}
                  {item.source !== "manual_export" &&
                    Object.keys(r.answers).some((fact) => r.collectedAnswers?.[fact] === undefined) && (
                      <p className="hint">The platform could not read this answer in the file itself.</p>
                    )}
                  <p className="hint">
                    Recorded by {recordedBy(r)} on {new Date(r.recordedAt).toLocaleDateString()}; evidence from{" "}
                    {new Date(r.evidenceDate).toLocaleDateString()};{" "}
                    {r.procedureTypes.map((p) => label(p).toLowerCase()).join(", ")}
                  </p>
                </div>
              ))}
              {suggested.status === "failed" && <Failure error={suggested.error} retry={suggested.reload} />}
              {collected.status === "failed" && <Failure error={collected.error} retry={collected.reload} />}
              {asked.length === 0 && all.length > 0 ? (
                <p>
                  The compliance pack does not accept this source for the requirement. It accepts:{" "}
                  {[...new Set(all.flatMap((d) => d.acceptableSources))].map(label).join(", ")}.
                </p>
              ) : asked.length === 0 ? (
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
                    collected={
                      collected.status === "ready"
                        ? collected.data.items.find(
                            (c) =>
                              c.evidenceId === item.evidenceId &&
                              c.evidenceVersion === item.evidenceVersion &&
                              c.definitionId === d.definitionId,
                          )
                        : undefined
                    }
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

const words = (value: boolean | number) => (value === true ? "Yes" : value === false ? "No" : String(value));

function Questions({ definition, item, collected, suggestion, suggestionGone, show, done }: {
  definition: Definition;
  item: Item;
  collected: Collected | undefined;
  suggestion: AiResult | undefined;
  suggestionGone: () => void;
  show: (page: number) => void;
  done: (reopened: string[]) => void;
}) {
  const { assessmentId } = useParams();
  const [given, setGiven] = useState<Record<string, string>>({});
  const [date, setDate] = useState("");
  // The result of a security test shows what was tested, and nothing else.
  const tested = item.source === "security_test";
  const [ways, setWays] = useState<string[]>(tested ? ["test"] : []);
  const [incomplete, setIncomplete] = useState(false);
  const [takenOver, setTakenOver] = useState<string>();
  const [filledIn, setFilledIn] = useState(false);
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
          ...(item.shared && { assessmentId }),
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
      {collected && (
        <Read
          definition={definition}
          collected={collected}
          takeOver={() => {
            const values = Object.entries(collected.answers).map(([fact, value]) => [fact, String(value)]);
            setGiven({ ...given, ...(Object.fromEntries(values) as Record<string, string>) });
            setDate(collected.readAt.slice(0, 10));
            if (!tested) setWays(["configuration_evidence"]);
            setTakenOver(undefined);
            setFilledIn(true);
          }}
        />
      )}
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
            setFilledIn(true);
          }}
        />
      )}
      <p role="status">
        {filledIn && "The answers are filled in. Check them against the text; they count once you save them."}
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
      {!tested && <Choices legend="How you checked it" options={WAYS} chosen={ways} onChange={setWays} />}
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

/** What the platform itself read in a collected file; a person confirms it. */
function Read({ definition, collected, takeOver }: { definition: Definition; collected: Collected; takeOver: () => void }) {
  const found = definition.questions.filter((q) => collected.answers[q.fact] !== undefined);
  return (
    <section className="ai" aria-label={`Read from the system for ${definition.title}`}>
      <h4>
        Read from {label(collected.provider)} on {new Date(collected.readAt).toLocaleString()}
      </h4>
      {collected.notRead.length > 0 && (
        <>
          <p>Not everything could be read, so nothing is suggested. Not read does not mean not there:</p>
          <ul>
            {collected.notRead.map((n) => (
              <li key={n.part}>
                {n.part} ({label(n.reason).toLowerCase()})
              </li>
            ))}
          </ul>
        </>
      )}
      {collected.notRead.length === 0 && found.length === 0 && (
        <p>The file has nothing that answers these questions by the rules of the compliance pack.</p>
      )}
      {found.map((q) => (
        <div key={q.fact}>
          <p>
            {q.text} <strong>{words(collected.answers[q.fact] ?? false)}</strong>
          </p>
          {collected.contradicts.includes(q.fact) && (
            <p className="warning">Another connected system says something else. Find out why before you answer.</p>
          )}
        </div>
      ))}
      {collected.limits !== null && <p className="hint">{collected.limits}.</p>}
      {found.length > 0 && (
        <p>
          <button type="button" onClick={takeOver}>
            Fill in what was read
          </button>
        </p>
      )}
    </section>
  );
}

/** The findings of a scanner report. They decide nothing. */
export function ScanResults({ evidenceId }: { evidenceId: string }) {
  const results = useLoad<Schemas["ScanResults"]>(`/evidence/records/${encodeId(evidenceId)}/scan-results`);
  if (results.status === "failed") return <Failure error={results.error} retry={results.reload} />;
  if (results.status !== "ready" || results.data.reports.length === 0) return null;
  return (
    <>
      <h2>Findings of the scanner</h2>
      <p>
        Findings do not decide about a requirement. A report without findings does not mean that there are none, or that
        a requirement is met.
      </p>
      {results.data.reports.map((r, i) => (
        <section key={i} aria-label={`Report ${String(i + 1)}`}>
          {r.completed === false && (
            <p className="warning">The tool says that this scan did not finish. Findings can be missing.</p>
          )}
          <dl>
            <dt>Tool</dt>
            <dd>{r.tool === null ? "Not stated" : [r.tool, r.toolVersion].filter(Boolean).join(" ")}</dd>
            <dt>What was looked at</dt>
            <dd className="written">{r.target ?? "Not stated"}</dd>
            <dt>When</dt>
            <dd>{r.scannedAt === null ? "Not stated" : new Date(r.scannedAt).toLocaleString()}</dd>
            {r.components !== null && (
              <>
                <dt>Components listed</dt>
                <dd>{r.components}</dd>
              </>
            )}
            <dt>Findings</dt>
            <dd>
              {r.findings}
              {r.items.length < r.findings && `, the ${String(r.items.length)} most severe are shown`}
              {r.notUnderstood > 0 && `; ${String(r.notUnderstood)} more entries could not be understood`}
            </dd>
          </dl>
          {r.items.length > 0 && (
            <div className="scroll" tabIndex={0} role="region" aria-label={`Findings of report ${String(i + 1)}`}>
              <table>
                <thead>
                  <tr>
                    <th scope="col">Severity</th>
                    <th scope="col">Finding</th>
                    <th scope="col">Component</th>
                    <th scope="col">Place</th>
                  </tr>
                </thead>
                <tbody>
                  {r.items.map((f, n) => (
                    <tr key={n}>
                      <td>{label(f.severity)}</td>
                      <td>
                        {f.rule}
                        {f.title !== null && <p className="hint">{f.title}</p>}
                      </td>
                      <td>
                        {[f.component, f.componentVersion].filter(Boolean).join(" ")}
                        {f.fixedVersion !== null && <p className="hint">Repaired in {f.fixedVersion}</p>}
                      </td>
                      <td>
                        {f.place}
                        {f.line !== null && `, line ${String(f.line)}`}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      ))}
    </>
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
