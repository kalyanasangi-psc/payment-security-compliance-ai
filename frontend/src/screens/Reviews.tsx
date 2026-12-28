import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { label } from "../ui/labels";
import { PagedList, ScreenTitle } from "../ui/parts";

/** What waits for a decision of this person, in all assessments. */
export function Reviews() {
  const pages = usePages<Schemas["ReviewTask"]>("/reviews");
  return (
    <>
      <ScreenTitle>Reviews</ScreenTitle>
      <p>What you asked for yourself is not listed: somebody else decides it.</p>
      <PagedList pages={pages} empty="Nothing is waiting for you.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Reviews by due date</caption>
              <thead>
                <tr>
                  <th scope="col">To decide</th>
                  <th scope="col">Assessment</th>
                  <th scope="col">Due</th>
                  <th scope="col">State</th>
                </tr>
              </thead>
              <tbody>
                {items.map((r) => (
                  <tr key={r.reviewId}>
                    <th scope="row">
                      <Link to={`/reviews/${r.reviewId}`}>
                        {label(r.kind)}
                        {r.subject ? `: ${r.subject}` : ""}
                      </Link>
                    </th>
                    <td>{r.assessmentName}</td>
                    <td>
                      {new Date(r.dueAt).toLocaleDateString()}
                      {r.overdue && (
                        <p>
                          <strong>Overdue</strong>
                        </p>
                      )}
                    </td>
                    <td>{r.status === "assigned" ? "Taken by you" : "Open"}</td>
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
