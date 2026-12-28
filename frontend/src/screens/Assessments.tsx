import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";

export function Assessments() {
  const membership = useMembership();
  const id = encodeId(useParams().organizationId);
  const pages = usePages<Schemas["AssessmentSummary"]>(`/assessments?organizationId=${id}`);
  return (
    <>
      <ScreenTitle>Assessments</ScreenTitle>
      {pages.first.status === "ready" && may(membership, "createAssessment") && (
        <p>
          <Link className="button primary" to={`/organizations/${id}/assessments/new`}>
            New assessment
          </Link>
        </p>
      )}
      <PagedList pages={pages} empty="There are no assessments for this organisation yet.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Assessments of this organisation</caption>
              <thead>
                <tr>
                  <th scope="col">Name</th>
                  <th scope="col">State</th>
                  <th scope="col">Compliance pack</th>
                </tr>
              </thead>
              <tbody>
                {items.map((a) => (
                  <tr key={a.assessmentId}>
                    <th scope="row">
                      <Link to={`/organizations/${id}/assessments/${a.assessmentId}`}>{a.name}</Link>
                    </th>
                    <td>{label(a.lifecycleState)}</td>
                    <td>{a.packs.map((p) => `${p.packId} ${p.packVersion}`).join(", ")}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </PagedList>
    </>
  );
}
