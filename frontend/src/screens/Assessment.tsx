import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { NextSteps } from "./NextSteps";

type Coverage = Schemas["Coverage"];
/** FR-COV-02. What is needed is known once the planning began; until then Core says null, not 0. */
const COUNTERS: [keyof Coverage, string][] = [
  ["totalRequirements", "Requirements in total"],
  ["applicable", "Applicable"],
  ["conditionallyApplicable", "Applicable under conditions"],
  ["notApplicable", "Not applicable"],
  ["undetermined", "Applicability not decided"],
  ["unassessed", "Not assessed"],
  ["requiredEvidence", "Evidence planned"],
  ["collectedEvidence", "Evidence collected"],
  ["validatedEvidence", "Evidence found sufficient"],
  ["requiredTests", "Security tests needed"],
  ["completedTests", "Security tests done"],
  ["blockedTests", "Security tests that cannot be done"],
  ["requiredInterviews", "Interviews needed"],
  ["heldInterviews", "Interviews held"],
  ["requiredObservations", "Observations needed"],
  ["madeObservations", "Observations made"],
  ["requiredSpecialistReviews", "Reviews by a person needed"],
  ["requiredAssessorApprovals", "Open reviews"],
  ["outstandingGaps", "Open gaps"],
];

export function Assessment() {
  const id = encodeId(useParams().assessmentId);
  const assessment = useLoad<Schemas["AssessmentSummary"]>(`/assessments/${id}`);
  if (assessment.status === "failed") {
    return (
      <>
        <ScreenTitle>Assessment</ScreenTitle>
        <Failure error={assessment.error} retry={assessment.reload} />
      </>
    );
  }
  return (
    <Load of={assessment}>
      {(a) => (
        <>
          <ScreenTitle>{a.name}</ScreenTitle>
          <dl>
            <dt>State</dt>
            <dd>{label(a.lifecycleState)}</dd>
            <dt>Version</dt>
            <dd>{a.currentVersionNo}</dd>
            <dt>Compliance pack</dt>
            <dd>{a.packs.map((p) => `${p.packId} ${p.packVersion}`).join(", ")}</dd>
          </dl>
          {a.packs.some((p) => p.integrityFailed) && (
            <p className="warning">
              The compliance pack failed its signature check. This assessment can be read and cancelled, but not changed.
            </p>
          )}
          {a.packs.some((p) => p.advisory) && (
            <p className="warning">
              A defect was reported in this version of the compliance pack. The assessment cannot be completed on it.
            </p>
          )}
          <NextSteps key={a.etag} assessment={a} changed={assessment.status === "ready" ? assessment.reload : undefined} />
          <LookAgain key={`again ${a.etag}`} id={id} />
          <Counters key={`coverage ${a.etag}`} id={id} />
        </>
      )}
    </Load>
  );
}

type Hint = Schemas["LookAgainList"]["items"][number];

function why(h: Hint): string {
  const detail = h.detail ?? "";
  switch (h.cause) {
    case "evidence_expired":
      return `${detail === "" ? "Evidence" : detail}: older than this standard allows.`;
    case "value_changed":
      return `${detail === "" ? "Evidence" : detail}: the connected system now says something else.`;
    case "standard_changed":
      return `There is version ${detail} of the standard, and it changes these requirements.`;
    case "answers_differ":
      return `“${detail}” Different evidence answers this differently.`;
    case "shared_evidence_changed":
      return `${detail === "" ? "Shared evidence" : detail}: replaced or withdrawn after it was accepted here.`;
  }
}

/** Hints only. A person decides whether to look, and starts a new version. */
function LookAgain({ id }: { id: string }) {
  const allowed = may(useMembership(), "listLookAgain");
  return allowed ? <Hints id={id} /> : null;
}

function Hints({ id }: { id: string }) {
  const hints = useLoad<Schemas["LookAgainList"]>(`/assessments/${id}/look-again`);
  return (
    <Load of={hints}>
      {({ items }) =>
        items.length > 0 && (
          <section aria-label="Needs another look">
            <h2>Needs another look</h2>
            <p>These are hints. No result was changed.</p>
            <ul className="entries">
              {items.map((h) => (
                <li key={`${h.cause} ${h.subjectId} ${h.detail}`}>
                  <p>{why(h)}</p>
                  <p>
                    {h.requirementIds.map((r, i) => (
                      <span key={r}>
                        {i > 0 && ", "}
                        <Link to={`requirements/${encodeId(r)}`}>{r}</Link>
                      </span>
                    ))}
                  </p>
                  <p className="hint">Since {new Date(h.since).toLocaleDateString()}</p>
                </li>
              ))}
            </ul>
          </section>
        )
      }
    </Load>
  );
}

function Counters({ id }: { id: string }) {
  const coverage = useLoad<Coverage>(`/assessments/${id}/coverage`);
  return (
    <>
      <h2>Coverage</h2>
      <p>
        <strong>Internal readiness, not an official score.</strong> These numbers are not a certification.
      </p>
      <Load of={coverage}>
        {(c) => (
          <dl>
            {COUNTERS.map(([key, text]) => (
              <div key={key} className="pair">
                <dt>{text}</dt>
                <dd>{c[key] ?? "Not known yet"}</dd>
              </div>
            ))}
          </dl>
        )}
      </Load>
    </>
  );
}
