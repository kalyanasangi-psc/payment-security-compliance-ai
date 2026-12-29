import { useState } from "react";
import { useNavigate, useParams } from "react-router";
import { useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { RejectSuggestion, useAiResults, type AiResult } from "../ui/ai";
import { label } from "../ui/labels";
import { ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { MeasureForm, type Plan } from "./MeasureForm";

/** What the AI would do about the gap; a person plans the measure. */
function Suggestion({ suggestion, takeOver, rejected }: {
  suggestion: AiResult;
  takeOver: () => void;
  rejected: () => void;
}) {
  const { recommendation, securityImpact, priority } = suggestion.content;
  return (
    <section className="panel ai" aria-labelledby="ai-measure">
      <h2 id="ai-measure">Suggested by the AI</h2>
      <p>Written by an AI. It can be wrong.</p>
      <dl>
        <dt>What is to be done</dt>
        <dd className="written">{recommendation}</dd>
        <dt>What can happen if it is not done</dt>
        <dd className="written">{securityImpact}</dd>
        <dt>Priority</dt>
        <dd>{label(priority ?? "")}</dd>
      </dl>
      <p>
        <button type="button" onClick={takeOver}>
          Take over
        </button>
      </p>
      <RejectSuggestion suggestion={suggestion} done={rejected} />
    </section>
  );
}

/** Plans the measure that closes one gap. */
export function NewMeasure() {
  const { organizationId, assessmentId, findingId = "" } = useParams();
  const id = encodeId(assessmentId);
  const navigate = useNavigate();
  const { submit, busy, error } = useSubmit<{ remediationId: string }>(
    `/findings/${encodeId(findingId)}/remediations`,
    (created) => {
      void navigate(
        `/organizations/${encodeId(organizationId)}/assessments/${id}/measures/${encodeId(created.remediationId)}`,
      );
    },
  );
  const requirementId = findingId.slice(findingId.indexOf(":") + 1);
  const suggested = useMeasureSuggestion(id, requirementId);
  const [takenOver, setTakenOver] = useState<AiResult>();
  const { content } = takenOver ?? {};
  return (
    <>
      <ScreenTitle>{`Measure for ${requirementId}`}</ScreenTitle>
      <p>Only evidence that is handed in after the measure was saved can prove the repair.</p>
      {suggested.suggestion && (
        <Suggestion
          suggestion={suggested.suggestion}
          takeOver={() => {
            setTakenOver(suggested.suggestion);
          }}
          rejected={() => {
            setTakenOver(undefined);
            suggested.reload();
          }}
        />
      )}
      <p role="status">{takenOver && "The suggestion is filled in below. Check and complete it."}</p>
      <MeasureForm
        key={takenOver?.suggestionId ?? "own"}
        {...(content && {
          draft: {
            recommendation: content.recommendation ?? "",
            securityImpact: content.securityImpact ?? "",
            priority: content.priority ?? "",
          },
        })}
        assessmentId={id}
        title="Plan a measure"
        button="Save the measure"
        busy={busy}
        error={error}
        send={(plan: Plan) =>
          void submit({ ...plan, ...(takenOver && { suggestionId: takenOver.suggestionId }) })
        }
      />
    </>
  );
}

/** Only for people who may read evidence, on which the suggestion rests. */
function useMeasureSuggestion(assessmentId: string, requirementId: string) {
  const reads = may(useMembership(), "getEvidenceContent");
  const said = useAiResults(assessmentId, requirementId, reads);
  return {
    suggestion: said.status === "ready" ? said.data.items.find((i) => i.kind === "measure") : undefined,
    reload: said.reload,
  };
}
