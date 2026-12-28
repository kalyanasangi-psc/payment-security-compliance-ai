import { NavLink, Outlet, useParams } from "react-router";
import { encodeId } from "./ids";

/** The areas of one assessment. */
export function AssessmentLayout() {
  const { organizationId, assessmentId } = useParams();
  const base = `/organizations/${encodeId(organizationId)}/assessments/${encodeId(assessmentId)}`;
  return (
    <>
      <nav aria-label="Assessment" className="tabs">
        <NavLink to={base} end>
          Overview
        </NavLink>
        <NavLink to={`${base}/scope`}>Scope</NavLink>
        <NavLink to={`${base}/requirements`}>Requirements</NavLink>
        <NavLink to={`${base}/evidence`}>Evidence</NavLink>
        <NavLink to={`${base}/requests`}>Evidence requests</NavLink>
        <NavLink to={`${base}/gaps`}>Gaps</NavLink>
        <NavLink to={`${base}/reports`}>Reports</NavLink>
      </nav>
      <Outlet />
    </>
  );
}
