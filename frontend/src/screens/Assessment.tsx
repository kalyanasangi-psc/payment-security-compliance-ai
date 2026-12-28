import { useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { label } from "../ui/labels";
import { Failure, Load, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { NextSteps } from "./NextSteps";

type Coverage = Schemas["Coverage"];
const COUNTERS: [keyof Coverage, string][] = [
  ["totalRequirements", "Requirements in total"],
  ["applicable", "Applicable"],
  ["conditionallyApplicable", "Applicable under conditions"],
  ["notApplicable", "Not applicable"],
  ["undetermined", "Applicability not decided"],
  ["unassessed", "Not assessed"],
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
          <Counters key={`coverage ${a.etag}`} id={id} />
        </>
      )}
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
                <dd>{c[key]}</dd>
              </div>
            ))}
          </dl>
        )}
      </Load>
    </>
  );
}
