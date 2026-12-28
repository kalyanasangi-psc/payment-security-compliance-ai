import { useNavigate, useParams } from "react-router";
import { useSubmit } from "../api/hooks";
import { ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { MeasureForm } from "./MeasureForm";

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
  return (
    <>
      <ScreenTitle>{`Measure for ${requirementId}`}</ScreenTitle>
      <p>Only evidence that is handed in after the measure was saved can prove the repair.</p>
      <MeasureForm
        assessmentId={id}
        title="Plan a measure"
        button="Save the measure"
        busy={busy}
        error={error}
        send={(plan) => void submit(plan)}
      />
    </>
  );
}
