import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { AiOpinions, AiPlan, StartRun, useAi, useAiResults } from "../ui/ai";
import { label } from "../ui/labels";
import { Failure, Load, Reasons, ScreenTitle, SelectField, TextArea } from "../ui/parts";
import { Acceptance, EvidenceOf, Judgement } from "./Conclusion";
import { encodeId } from "./ids";
import { NotesOf } from "./Notes";

type Detail = Schemas["RequirementDetail"];
type Verdict = Schemas["TransitionVerdict"];
const DIMENSIONS = ["applicability", "evidenceCollection", "evidenceValidation", "testing", "finding", "remediation"] as const;

/** Evidence is loaded only for people who may open it. */
function useEvidence(path: string, allowed: boolean) {
  return useLoad<Schemas["RequirementEvidence"]>(path, allowed ? undefined : nothing);
}
const nothing = <T,>() => Promise.resolve({ definitions: [], items: [] } as T);

export function Requirement() {
  const params = useParams();
  const id = encodeId(params.assessmentId);
  const requirementId = params.requirementId ?? "";
  const path = `/assessments/${id}/requirements/${encodeId(requirementId)}`;
  const detail = useLoad<Detail>(path);
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  const membership = useMembership();
  const reads = may(membership, "getEvidenceContent");
  const evidence = useEvidence(`${path}/evidence`, reads);
  const [verdict, setVerdict] = useState<Verdict>();
  const [accepted, setAccepted] = useState(false);
  const open = assessment.status === "ready" && !assessment.data.immutable;
  const saved = (result: Verdict) => {
    setAccepted(false);
    setVerdict(result);
    if (detail.status === "ready") detail.reload();
  };
  if (detail.status === "failed") {
    return (
      <>
        <ScreenTitle>Requirement</ScreenTitle>
        <Failure error={detail.error} retry={detail.reload} />
      </>
    );
  }
  return (
    <Load of={detail}>
      {(r) => (
        <>
          <ScreenTitle>{`${requirementId} ${r.title}`}</ScreenTitle>
          {r.status.critical && (
            <p className="warning">
              This requirement is critical. It only becomes “Satisfied” once a second assessor, who had no part in the
              evidence, the answers or the result, confirms it with a passkey.
            </p>
          )}
          {r.text === null ? (
            <p className="hint">The text of the standard may not be shown here. Please use your own copy.</p>
          ) : (
            <p className="written">{r.text}</p>
          )}
          {r.procedures.length > 0 && (
            <>
              <h2>How it is tested</h2>
              <ul>
                {r.procedures.map((p) => (
                  <li key={p.procedureId}>
                    {p.procedureId}: {p.procedureTypes.map((t) => label(t).toLowerCase()).join(", ")}
                  </li>
                ))}
              </ul>
            </>
          )}
          <h2>Where it stands</h2>
          <dl>
            {DIMENSIONS.map((d) => (
              <div key={d} className="pair">
                <dt>{label(d)}</dt>
                <dd>{label(r.status[d])}</dd>
              </div>
            ))}
          </dl>
          {r.status.remediation !== "none" && <MeasuresOf assessmentId={id} requirementId={requirementId} />}
          <div role="status">
            {verdict && <Outcome verdict={verdict} />}
            {accepted && <p>Your decision is saved.</p>}
          </div>
          {open && may(membership, "proposeRequirementStatus") && (
            <Applicability
              key={r.status.etag}
              detail={r}
              path={path}
              done={saved}
            />
          )}
          {reads && <EvidenceOf evidence={evidence} />}
          {reads && (
            <AiOf assessmentId={id} requirementId={requirementId} detail={r} evidence={evidence} open={open} />
          )}
          {open && may(membership, "proposeRequirementStatus") && (
            <>
              {(["evidenceValidation", "finding"] as const).map((dimension) => (
                <Judgement
                  key={`${dimension} ${r.status.etag ?? ""}`}
                  dimension={dimension}
                  detail={r}
                  evidence={evidence}
                  path={path}
                  done={saved}
                />
              ))}
            </>
          )}
          {open && (
            <Acceptance
              key={`acceptance ${r.status.etag ?? ""}`}
              detail={r}
              path={path}
              assessmentId={params.assessmentId ?? ""}
              done={() => {
                setVerdict(undefined);
                setAccepted(true);
                if (detail.status === "ready") detail.reload();
              }}
            />
          )}
          {may(membership, "listAssessorNotes") && (
            <NotesOf assessmentId={id} requirementId={requirementId} />
          )}
          <Proposals detail={r} />
          <Changes detail={r} />
        </>
      )}
    </Load>
  );
}

/** What the AI says about this requirement, and a second opinion on request. */
function AiOf({ assessmentId, requirementId, detail, evidence, open }: {
  assessmentId: string;
  requirementId: string;
  detail: Detail;
  evidence: ReturnType<typeof useEvidence>;
  open: boolean;
}) {
  const starts = may(useMembership(), "startAgentRun");
  const { on } = useAi();
  const said = useAiResults(assessmentId, requirementId);
  const items = evidence.status === "ready" ? evidence.data.items : [];
  const names = Object.fromEntries(items.map((i) => [i.evidenceId, i.fileName]));
  const suggested = said.status === "ready" ? said.data.items : [];
  const waiting = items.filter((i) => suggested.some((s) => s.kind === "answers" && s.evidenceId === i.evidenceId));
  const measure = suggested.some((s) => s.kind === "measure");
  return (
    <>
      <AiOpinions of={said} names={names} />
      <AiPlan items={suggested} />
      {/* Never "none" while it is loading or could not be loaded: that is said above. */}
      {evidence.status === "ready" && said.status === "ready" && (
        <CameAbout detail={detail} evidence={items} said={suggested} />
      )}
      {waiting.length > 0 && (
        <p>
          The AI suggests answers for{" "}
          {waiting.map((i, n) => (
            <span key={i.evidenceId}>
              {n > 0 && ", "}
              <Link to={`evidence/${encodeId(i.evidenceId)}`} aria-label={`Suggested answers for ${i.fileName}`}>
                {i.fileName}
              </Link>
            </span>
          ))}
          . An assessor checks them.
        </p>
      )}
      {measure && (
        <p>
          The AI suggests a measure. It is shown when a measure is planned under <Link to="../gaps">Gaps</Link>.
        </p>
      )}
      {on && open && starts && items.length > 0 && (
        <StartRun
          assessmentId={assessmentId}
          graph="verification"
          requirementId={requirementId}
          text="Ask the AI for a second opinion"
          done={said.reload}
        />
      )}
    </>
  );
}

const PEOPLE = ["human", "review"];

/** Every step to the result in one place: what it rests on, what machines said, and what people decided. */
function CameAbout({ detail, evidence, said }: {
  detail: Detail;
  evidence: Schemas["RequirementEvidence"]["items"];
  said: Schemas["AiResultList"]["items"];
}) {
  const judged = said.find((s) => s.kind === "judgement");
  const checked = said.find((s) => s.kind === "second_opinion");
  const judgement = judged?.content;
  const second = checked?.content;
  const age = (s: typeof judged) => (s?.current === false ? " (about an earlier version of the evidence)" : "");
  const rules = detail.rules?.filter((r) => r.ruleType === "evidence_sufficiency");
  const person = detail.proposals.find((p) => p.dimension === "finding" && PEOPLE.includes(p.source));
  const read = evidence.filter((e) => e.counts && e.readings.length > 0).length;
  const steps: [string, string][] = [
    ["Evidence", evidence.length === 0 ? "None yet" : `${evidence.length} received, ${read} with answers of a person`],
    ["The AI’s judgement", judgement ? `${label(judgement.proposedStatus ?? "")}${age(judged)}` : "None"],
    [
      "The fixed rules today",
      rules === undefined
        ? "Not asked again: the assessment is closed, the standard is no longer in use, or your role may not read evidence. The history below shows what counted"
        : rules.length === 0
        ? "The standard has no such rule here"
        : rules.map((r) => `${label(r.result)}${r.reason === null ? "" : ` (${r.reason})`}`).join("; "),
    ],
    ["The AI’s second opinion", second ? `${label(second.outcome ?? "")}${age(checked)}: ${second.reasons ?? ""}` : "None"],
    [
      "A person’s decision",
      person ? `${label(person.resultingValue)}, ${new Date(person.createdAt).toLocaleString()}: ${person.rationale}` : "None yet",
    ],
    ["Independent check", label(detail.status.approval)],
    ["Result now", label(detail.status.finding)],
  ];
  return (
    <section aria-labelledby="came-about">
      <h2 id="came-about">How the result came about</h2>
      <dl>
        {steps.map(([name, text]) => (
          <div key={name} className="pair">
            <dt>{name}</dt>
            <dd className="written">{text}</dd>
          </div>
        ))}
      </dl>
    </section>
  );
}

/** The measures of this requirement, as far as the person may see them. */
function MeasuresOf({ assessmentId, requirementId }: { assessmentId: string; requirementId: string }) {
  const measures = useAll<Schemas["Remediation"]>(`/assessments/${assessmentId}/remediations`);
  return (
    <Load of={measures}>
      {(all) => {
        const own = all.filter((m) => m.requirementId === requirementId);
        return own.length === 0 ? null : (
          <ul>
            {own.map((m) => (
              <li key={m.remediationId}>
                <Link to={`../measures/${m.remediationId}`}>See the measure</Link> ({label(m.status).toLowerCase()})
              </li>
            ))}
          </ul>
        );
      }}
    </Load>
  );
}

/** What Core made of a proposal: it may lower a value or ask for a review. */
function Outcome({ verdict }: { verdict: Verdict }) {
  return (
    <div className={verdict.verdict === "allowed" ? undefined : "warning"}>
      <p>Saved: {label(verdict.resultingValue)}.</p>
      <Reasons of={verdict.violations ?? []} />
    </div>
  );
}

const APPLICABILITY = ["applicable", "conditionally_applicable", "not_applicable", "undetermined"];

function Applicability({ detail, path, done }: { detail: Detail; path: string; done: (verdict: Verdict) => void }) {
  const now = detail.status.applicability;
  const [value, setValue] = useState("");
  const [why, setWhy] = useState("");
  const terms = detail.status.etag === undefined ? {} : { etag: detail.status.etag };
  const { submit, busy, error } = useSubmit<Verdict>(`${path}/proposals`, done, terms);
  if (now === "not_applicable" || now === "not_applicable_pending_approval") {
    return (
      <p className="hint">
        “Not applicable” is {now === "not_applicable" ? "approved" : "waiting for approval"}. Only its review changes it.
      </p>
    );
  }
  return (
    <form
      className="panel"
      aria-labelledby="applicability"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ dimension: "applicability", proposedValue: value, rationale: why.trim() });
      }}
    >
      <h2 id="applicability">Does the requirement apply?</h2>
      <SelectField
        label="Applicability"
        value={value}
        options={APPLICABILITY.filter((v) => v !== now).map((v) => ({ value: v, text: label(v) }))}
        onChange={setValue}
      />
      {value === "not_applicable" && <p>A second person has to approve this.</p>}
      <TextArea label="Reason" value={why} onChange={setWhy} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save
      </button>
    </form>
  );
}

function Proposals({ detail }: { detail: Detail }) {
  const reviews = may(useMembership(), "decideReview");
  if (detail.proposals.length === 0) return null;
  return (
    <>
      <h2>Proposals and reasons</h2>
      <ul className="entries">
        {detail.proposals.map((p) => (
          <li key={p.proposalId}>
            <p>
              <strong>
                {label(p.dimension)}: {label(p.proposedValue)}
              </strong>
              {p.resultingValue !== p.proposedValue && <> → {label(p.resultingValue)}</>}
            </p>
            <p className="written">{p.rationale}</p>
            <p className="hint">
              {p.byMe ? "You" : (p.author ?? label(p.source))}
              {p.source !== "human" && p.author !== null && ` (${label(p.source).toLowerCase()})`},{" "}
              {new Date(p.createdAt).toLocaleString()}{" "}
              {p.reviewId !== null && reviews && <Link to={`/reviews/${p.reviewId}`}>See the review</Link>}
            </p>
          </li>
        ))}
      </ul>
    </>
  );
}

function Changes({ detail }: { detail: Detail }) {
  if (detail.changes.length === 0) return null;
  return (
    <details>
      <summary>All changes</summary>
      <ul>
        {detail.changes.map((c, i) => (
          <li key={i}>
            {new Date(c.createdAt).toLocaleString()}: {label(c.dimension)}, {label(c.from)} → {label(c.to)} (
            {label(c.source).toLowerCase()})
            <Reasons of={c.reasons} />
          </li>
        ))}
      </ul>
    </details>
  );
}
