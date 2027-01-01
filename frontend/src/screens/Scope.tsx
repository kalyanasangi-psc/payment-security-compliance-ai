import { useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Choices, Failure, Load, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";

type Decision = Schemas["ScopeDecision"];
type Category = Schemas["ScopeCategory"];
type Summary = Schemas["AssessmentSummary"];
type Profile = Schemas["AssessmentProfile"];
type Upload = Schemas["EvidenceUpload"];
const options = (codes: string[]) => codes.map((value) => ({ value, text: label(value) }));

function approval(d: Decision): string {
  if (d.decision === "in") return d.source === "ai" ? "A person has to confirm this" : "No approval needed";
  if (d.approvalState === "pending") return "Waiting for approval";
  return label(d.approvalState);
}

export function Scope() {
  const id = encodeId(useParams().assessmentId);
  const membership = useMembership();
  const decisions = useLoad<Decision[]>(`/assessments/${id}/scope-decisions`);
  const assessment = useLoad<Summary>(`/assessments/${id}`);
  // Members limited to single assessments may not list the files, so nothing is asked for.
  const uploads = useAll<Upload>(`/assessments/${id}/evidence-uploads`, !membership.singleAssessments);
  const [again, setAgain] = useState<Decision>();
  const [supporting, setSupporting] = useState<Decision>();
  // Kept here: the list and the form start afresh after every decision.
  const [saved, setSaved] = useState("");
  const [round, setRound] = useState(0);
  const form = useRef<HTMLDivElement>(null);
  const open = assessment.status === "ready" && ["scoping", "scope_review"].includes(assessment.data.lifecycleState);
  // An assessment from before architectures were recorded passed these without one; it gets one here.
  const fixed =
    assessment.status === "ready" && !["created", "discovery", "profile_confirmation"].includes(assessment.data.lifecycleState);
  const supports =
    assessment.status === "ready" && !assessment.data.immutable && may(membership, "addScopeEvidence");
  const proposes = open && may(membership, "proposeScopeDecision");
  const files =
    uploads.status === "ready" ? uploads.data.filter((u) => u.stage === "accepted" && !u.replaced && u.evidenceId) : [];
  const nameOf = (evidenceId: string) => files.find((u) => u.evidenceId === evidenceId)?.fileName ?? "Evidence";
  const reload = (text: string) => {
    setSaved(text);
    setAgain(undefined);
    setSupporting(undefined);
    if (decisions.status === "ready") decisions.reload();
    setRound((n) => n + 1);
  };
  return (
    <>
      <ScreenTitle>Scope</ScreenTitle>
      <p>
        Every component is in scope or out of scope, with a reason. What is out of scope also needs evidence, and a
        second person approves it.
      </p>
      {assessment.status === "ready" && !open && (
        <p className="hint">Components are decided while the assessment is in “Scoping” or “Scope review”.</p>
      )}
      {assessment.status === "failed" && <Failure error={assessment.error} retry={assessment.reload} />}
      <p role="status">{saved}</p>
      {may(membership, "getAssessmentProfile") && <Basis key={round} id={id} fixed={fixed} done={reload} />}
      <Load of={decisions}>
        {(all) => (
          <>
            {all.length === 0 ? (
              <p>No component has been decided yet.</p>
            ) : (
              <div className="scroll">
                <table>
                  <caption className="visually-hidden">Components and whether they are in scope</caption>
                  <thead>
                    <tr>
                      <th scope="col">Component</th>
                      <th scope="col">Decision</th>
                      <th scope="col">Reason</th>
                      <th scope="col">Evidence</th>
                      <th scope="col">Approval</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {all.map((d) => (
                      <tr key={d.scopeDecisionId}>
                        <th scope="row">
                          {d.componentRef}
                          {d.categoryLabel && <p className="hint">{d.categoryLabel}</p>}
                          {(d.connectedInScope?.length ?? 0) > 0 && (
                            <p className="hint">Connected with {d.connectedInScope?.join(", ")} (in scope)</p>
                          )}
                          {(d.dataTypes?.length ?? 0) > 0 && (
                            <p className="hint">Data: {d.dataTypes?.map(label).join(", ")}</p>
                          )}
                        </th>
                        <td>{label(d.decision)}</td>
                        <td>
                          <span className="written">{d.justification}</span>
                          {d.source === "ai" && (
                            <p className="hint">Written by the AI. The rules calculated the result from confirmed facts.</p>
                          )}
                        </td>
                        <td>
                          {d.decision === "in" ? (
                            "Not needed"
                          ) : (d.evidenceIds?.length ?? 0) === 0 ? (
                            "None yet"
                          ) : (
                            <ul>
                              {d.evidenceIds?.map((e) => (
                                <li key={e}>
                                  <Link to={`../evidence/${encodeId(e)}`}>{nameOf(e)}</Link>
                                </li>
                              ))}
                            </ul>
                          )}
                        </td>
                        <td>
                          {approval(d)}
                          {d.reviewId && may(membership, "decideReview") && (
                            <p>
                              <Link to={`/reviews/${d.reviewId}`} aria-label={`See the review of ${d.componentRef}`}>
                                See the review
                              </Link>
                            </p>
                          )}
                        </td>
                        <td>
                          {proposes && d.decision === "in" && d.source === "ai" && (
                            <Confirm id={id} decision={d} done={reload} />
                          )}
                          {proposes && (
                            <button
                              type="button"
                              aria-label={`Decide again on ${d.componentRef}`}
                              onClick={() => {
                                setAgain(d);
                                form.current?.querySelector("input")?.focus();
                              }}
                            >
                              Decide again
                            </button>
                          )}
                          {supports && d.decision === "out" && ["pending", "accepted"].includes(d.approvalState) && (
                            <button
                              type="button"
                              aria-label={`Attach evidence to ${d.componentRef}`}
                              onClick={() => {
                                setSupporting(d);
                              }}
                            >
                              Attach evidence
                            </button>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            {supporting && (
              <Support key={supporting.scopeDecisionId} id={id} decision={supporting} files={files} done={reload} />
            )}
            <div ref={form}>
              {proposes && (
                <Propose
                  id={id}
                  before={again}
                  files={files}
                  done={reload}
                />
              )}
            </div>
          </>
        )}
      </Load>
    </>
  );
}

/** The person records the same decision as their own; the AI's stays in the history. */
function Confirm({ id, decision: d, done }: { id: string; decision: Decision; done: (text: string) => void }) {
  const { submit, busy, error } = useSubmit<Decision>(`/assessments/${id}/scope-decisions`, () => {
    done(`You confirmed that “${d.componentRef}” is in scope.`);
  });
  return (
    <>
      {error && <Failure error={error} />}
      <button
        type="button"
        aria-disabled={busy}
        aria-label={`Confirm that ${d.componentRef} is in scope`}
        onClick={() => {
          if (!busy) {
            void submit({
              componentRef: d.componentRef,
              ...(d.category && { category: d.category }),
              decision: d.decision,
              justification: d.justification,
            });
          }
        }}
      >
        Confirm
      </button>
    </>
  );
}

function Basis({ id, ...rest }: Omit<FoundationProps, "profile">) {
  const profile = useLoad<Profile>(`/assessments/${id}/profile`);
  return <Load of={profile}>{(p) => <Foundation id={id} profile={p} {...rest} />}</Load>;
}

type FoundationProps = { id: string; profile: Profile; fixed: boolean; done: (text: string) => void };

/** What the assessment rests on, and what a change since then concerns. */
function Foundation({ id, profile: p, fixed, done }: FoundationProps) {
  const updates = may(useMembership(), "updateAssessmentProfile");
  const { submit, busy, error } = useSubmit<Profile>(`/assessments/${id}/profile`, () => {
    done("The assessment rests on the present architecture and facts. What the change concerns is now with the reviewers.");
  });
  const latest = p.latestArchitecture;
  return (
    <>
      {p.architecture ? (
        <p>This assessment rests on version {p.architecture.versionNo} of the architecture.</p>
      ) : (
        !fixed && <p className="hint">The architecture is fixed when a second person confirms the profile.</p>
      )}
      {p.undecidedComponents.length > 0 && <p>Still to decide: {p.undecidedComponents.join(", ")}</p>}
      {fixed && !p.current && latest && (
        <section className="panel" aria-labelledby="changed">
          <h2 id="changed">Something changed</h2>
          <p>The assessment does not go on until this is taken over and the decisions below are confirmed again.</p>
          <dl>
            {latest.versionNo !== p.architecture?.versionNo && (
              <div className="pair">
                <dt>Architecture</dt>
                <dd>
                  Version {latest.versionNo} instead of {p.architecture?.versionNo ?? "none"}
                </dd>
              </div>
            )}
            <Listed name="Components concerned" of={p.affectedComponents} />
            <Listed name="Changed facts" of={p.changedFacts.map(label)} />
            <Listed name="Scope decisions concerned" of={p.affectedScopeDecisions.map((d) => d.componentRef)} />
            <Listed name="Requirements concerned" of={p.affectedRequirements} />
          </dl>
          {error && <Failure error={error} />}
          {updates ? (
            <button
              type="button"
              className="primary"
              aria-disabled={busy}
              onClick={() => {
                if (!busy) void submit({ architectureVersionId: latest.architectureVersionId });
              }}
            >
              Take the change over
            </button>
          ) : (
            <p className="hint">A compliance manager or product owner takes the change over.</p>
          )}
        </section>
      )}
    </>
  );
}

function Listed({ name, of }: { name: string; of: string[] }) {
  return (
    <div className="pair">
      <dt>{name}</dt>
      <dd>{of.length === 0 ? "None" : of.join(", ")}</dd>
    </div>
  );
}

const fileOptions = (files: Upload[]) =>
  files.map((u) => ({ value: u.evidenceId ?? "", text: u.fileName ?? "Evidence" }));

const NO_FILES = "There is no accepted evidence in this assessment yet. Upload some under “Evidence” first.";

type SupportProps = { id: string; decision: Decision; files: Upload[]; done: (text: string) => void };

function Support({ id, decision, files, done }: SupportProps) {
  const [chosen, setChosen] = useState<string[]>([]);
  const left = files.filter((u) => !decision.evidenceIds?.includes(u.evidenceId ?? ""));
  const { submit, busy, error } = useSubmit<Decision>(
    `/assessments/${id}/scope-decisions/${encodeId(decision.scopeDecisionId)}/evidence`,
    () => {
      done(
        decision.approvalState === "accepted"
          ? `Attached. A second person confirms again that “${decision.componentRef}” is out of scope.`
          : `Attached to “${decision.componentRef}”.`,
      );
    },
  );
  return (
    <form
      className="panel"
      aria-labelledby="attach"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy && chosen.length > 0) void submit({ evidenceIds: chosen });
      }}
    >
      <h2 id="attach">Evidence for leaving out “{decision.componentRef}”</h2>
      {left.length === 0 ? (
        <p>{NO_FILES}</p>
      ) : (
        <Choices legend="Accepted evidence" options={fileOptions(left)} chosen={chosen} onChange={setChosen} />
      )}
      {error && <Failure error={error} />}
      {left.length > 0 && (
        <button type="submit" className="primary" aria-disabled={busy || chosen.length === 0}>
          Attach
        </button>
      )}
    </form>
  );
}

type ProposeProps = {
  id: string;
  before: Decision | undefined;
  files: Upload[];
  done: (text: string) => void;
};

/** The kinds of components come from the standard of this assessment. */
function Propose(props: ProposeProps) {
  const categories = useLoad<Category[]>(`/assessments/${props.id}/scope-categories`);
  return <Load of={categories}>{(all) => <ProposeForm key={props.before?.scopeDecisionId ?? "new"} {...props} categories={all} />}</Load>;
}

function ProposeForm({ id, before, files, done, categories }: ProposeProps & { categories: Category[] }) {
  const [component, setComponent] = useState(before?.componentRef ?? "");
  // An earlier kind stays chosen only if it still means the same: a standard can reuse its identifier.
  const same = categories.find((c) => c.categoryId === before?.category && c.label === before.categoryLabel);
  const [category, setCategory] = useState(same?.categoryId ?? "");
  const [decision, setDecision] = useState<string>(before?.decision ?? "");
  const [why, setWhy] = useState(before?.justification ?? "");
  const [chosen, setChosen] = useState<string[]>(before?.evidenceIds ?? []);
  const kinds = categories.filter((c) => c.decision === decision);
  // One that is kept from an earlier decision counts only if the standard still has it for this one.
  const kind = kinds.some((c) => c.categoryId === category) ? category : "";
  const { submit, busy, error } = useSubmit<Decision>(`/assessments/${id}/scope-decisions`, (made) => {
    setComponent("");
    setCategory("");
    setDecision("");
    setWhy("");
    setChosen([]);
    done(
      made.decision === "out"
        ? `“${made.componentRef}” is waiting for the approval of a second person.`
        : `“${made.componentRef}” is in scope.`,
    );
  });
  return (
    <>
      <form
        className="panel"
        aria-labelledby="propose-scope"
        onSubmit={(e) => {
          e.preventDefault();
          if (busy) return;
          void submit({
            componentRef: component.trim(),
            ...(kind && { category: kind }),
            decision,
            justification: why.trim(),
            ...(decision === "out" && chosen.length > 0 && { evidenceIds: chosen }),
          });
        }}
      >
        <h2 id="propose-scope">Decide on a component</h2>
        <TextField label="Component" value={component} onChange={setComponent} />
        <SelectField label="Decision" value={decision} options={options(["in", "out"])} onChange={setDecision} />
        {kinds.length > 0 && (
          <SelectField
            label="Kind"
            value={kind}
            options={kinds.map((c) => ({ value: c.categoryId, text: c.label }))}
            onChange={setCategory}
          />
        )}
        <TextArea label="Reason" value={why} onChange={setWhy} />
        {decision === "out" &&
          (files.length === 0 ? (
            <p className="hint">{NO_FILES} Without evidence nobody can approve this.</p>
          ) : (
            <Choices
              legend="Evidence that supports leaving it out"
              options={fileOptions(files)}
              chosen={chosen}
              onChange={setChosen}
            />
          ))}
        {error && <Failure error={error} />}
        <button type="submit" className="primary" aria-disabled={busy}>
          Save
        </button>
      </form>
    </>
  );
}
