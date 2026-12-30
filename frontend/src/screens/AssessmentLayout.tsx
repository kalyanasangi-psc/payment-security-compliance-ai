import { NavLink, Outlet, useParams } from "react-router";
import { may, useMembership } from "../session";
import { useAi } from "../ui/ai";
import { encodeId } from "./ids";

/** The areas of one assessment. */
export function AssessmentLayout() {
  const { organizationId, assessmentId } = useParams();
  const membership = useMembership();
  const ai = useAi();
  const base = `/organizations/${encodeId(organizationId)}/assessments/${encodeId(assessmentId)}`;
  return (
    <>
      <nav aria-label="Assessment" className="tabs">
        <NavLink to={base} end>
          Overview
        </NavLink>
        {may(membership, "listCustomerFacts") && <NavLink to={`${base}/facts`}>Facts</NavLink>}
        <NavLink to={`${base}/scope`}>Scope</NavLink>
        <NavLink to={`${base}/requirements`}>Requirements</NavLink>
        <NavLink to={`${base}/evidence`}>Evidence</NavLink>
        <NavLink to={`${base}/requests`}>Evidence requests</NavLink>
        {may(membership, "listLinkedAssessments") && <NavLink to={`${base}/standards`}>Standards</NavLink>}
        <NavLink to={`${base}/search`}>Search</NavLink>
        {ai.on && may(membership, "listAgentRuns") && <NavLink to={`${base}/ai`}>AI help</NavLink>}
        {may(membership, "listRequiredTests") && <NavLink to={`${base}/tests`}>Tests</NavLink>}
        <NavLink to={`${base}/gaps`}>Gaps</NavLink>
        <NavLink to={`${base}/reports`}>Reports</NavLink>
      </nav>
      <Outlet />
    </>
  );
}
