import { Navigate, NavLink, Outlet } from "react-router";
import { may, useMembership } from "../session";

/** The company's people and what they did. Each role sees the parts it may read. */
export function Administration() {
  const membership = useMembership();
  return (
    <>
      <nav className="tabs" aria-label="Administration">
        {may(membership, "listTenantMemberships") && <NavLink to="/administration/people">People</NavLink>}
        {may(membership, "listInvitations") && <NavLink to="/administration/invitations">Open invitations</NavLink>}
        {may(membership, "listStepUpRecoveryRequests") && (
          <NavLink to="/administration/key-recovery">Lost passkeys</NavLink>
        )}
        {may(membership, "getUsage") && <NavLink to="/administration/usage">Usage and limits</NavLink>}
        {may(membership, "getPlan") && <NavLink to="/administration/plan">Plan and statements</NavLink>}
        {may(membership, "listAuditEvents") && <NavLink to="/administration/activity">Activity log</NavLink>}
      </nav>
      <Outlet />
    </>
  );
}

export function AdministrationStart() {
  const people = may(useMembership(), "listTenantMemberships");
  return <Navigate to={people ? "/administration/people" : "/administration/activity"} replace />;
}
