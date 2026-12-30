import { Link, NavLink, Outlet, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { useMembership } from "../session";
import { encodeId } from "./ids";

/** Which organisation this is, and its two areas. */
export function OrganizationLayout() {
  const { organizationId } = useParams();
  const id = encodeId(organizationId);
  const { singleAssessments } = useMembership();
  // The API has no call for one organisation. A missing name is no reason to block the screen.
  const all = useLoad<{ items: Schemas["Organization"][] }>("/organizations?limit=200");
  const name =
    all.status === "ready" ? all.data.items.find((o) => o.organizationId === organizationId)?.name : undefined;
  return (
    <>
      <p className="where">
        <Link to="/organizations">Organisations</Link>
        {name !== undefined && <span> / {name}</span>}
      </p>
      <nav aria-label="Organisation" className="tabs">
        <NavLink to={`/organizations/${id}`} end>
          Assessments
        </NavLink>
        {!singleAssessments && <NavLink to={`/organizations/${id}/products`}>Products and environments</NavLink>}
      </nav>
      <Outlet />
    </>
  );
}
