import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { CreateForm } from "../ui/CreateForm";
import { PagedList, ScreenTitle } from "../ui/parts";

export function Organizations() {
  const membership = useMembership();
  const pages = usePages<Schemas["Organization"]>("/organizations");
  return (
    <>
      <ScreenTitle>Organisations</ScreenTitle>
      <p>Choose an organisation to see its assessments.</p>
      <PagedList pages={pages} empty="There are no organisations yet.">
        {(items) => (
          <ul className="cards">
            {items.map((o) => (
              <li key={o.organizationId}>
                <Link to={`/organizations/${o.organizationId}`}>{o.name}</Link>
              </li>
            ))}
          </ul>
        )}
      </PagedList>
      {may(membership, "createOrganization") && (
        <CreateForm
          title="New organisation"
          nameLabel="Name of the organisation"
          button="Create organisation"
          path="/organizations"
          onCreated={() => {
            if (pages.first.status !== "loading") pages.first.reload();
          }}
        />
      )}
    </>
  );
}
