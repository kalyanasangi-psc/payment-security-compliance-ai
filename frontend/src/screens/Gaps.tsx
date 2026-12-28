import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages, type Pages } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { shown } from "./Requests";

type Finding = Schemas["Finding"];
type Measure = Schemas["Remediation"];

/** In the order in which they matter, with what each class means (FR-GAP-01). */
const CLASSES: [Schemas["GapClass"], string][] = [
  ["confirmed_control_failure", "Evidence shows the failure, and a second person accepted this result."],
  ["potential_weakness", "Evidence points to a failure. Nobody has accepted this result yet."],
  ["conflicting_evidence", "The evidence contradicts itself."],
  ["missing_evidence", "This is not a failure: nothing shows yet whether the requirement is met."],
  ["insufficient_testing", "A test could not be done."],
  ["unresolved_applicability", "Nobody has decided for good whether the requirement applies."],
  ["unassessed_requirement", "There is no result yet."],
];

/** What is missing or wrong, and who fixes it until when. */
export function Gaps() {
  const reads = may(useMembership(), "listFindings");
  return (
    <>
      <ScreenTitle>Gaps</ScreenTitle>
      {reads ? <Findings /> : <p>You see the measures that you are responsible for.</p>}
      <Measures />
    </>
  );
}

function Findings() {
  const id = encodeId(useParams().assessmentId);
  const pages = usePages<Finding>(`/assessments/${id}/findings?limit=200`);
  const first = pages.first.status === "ready" ? (pages.first.data as Schemas["FindingPage"]) : undefined;
  return (
    <>
      <p>
        <strong>Internal readiness, not an official score.</strong> A list without gaps is not a certification.
      </p>
      <PagedList pages={pages} empty="There are no gaps at present.">
        {(items) =>
          CLASSES.map(([gapClass, meaning]) => {
            const own = items.filter((f) => f.gapClass === gapClass);
            const count = first?.counts[gapClass] ?? 0;
            return own.length === 0 ? null : (
              <section key={gapClass} aria-labelledby={gapClass}>
                <h2 id={gapClass}>
                  {label(gapClass)} ({count})
                </h2>
                <p>{meaning}</p>
                <GapTable gapClass={gapClass} items={own} creates={first?.mayCreateRemediation ?? false} />
              </section>
            );
          })
        }
      </PagedList>
    </>
  );
}

function GapTable({ gapClass, items, creates }: { gapClass: string; items: Finding[]; creates: boolean }) {
  return (
    <div className="scroll">
      <table>
        <caption className="visually-hidden">{label(gapClass)}</caption>
        <thead>
          <tr>
            <th scope="col">Requirement</th>
            <th scope="col">Reason</th>
            <th scope="col">Measure</th>
          </tr>
        </thead>
        <tbody>
          {items.map((f) => (
            <tr key={f.findingId}>
              <th scope="row">
                <Link to={`../requirements/${encodeId(f.requirementId)}`}>{f.requirementId}</Link> {f.title}
                {f.critical && <p className="hint">Critical requirement</p>}
              </th>
              <td className="written">{f.rationale ?? "—"}</td>
              <td>
                {f.remediation ? (
                  <>
                    <Link to={`../measures/${f.remediation.remediationId}`} aria-label={`Measure for ${f.requirementId}`}>
                      {label(f.remediation.status)}
                    </Link>
                    <p className="hint">
                      {label(f.remediation.priority)} priority, {f.remediation.owner ?? "nobody"}, until{" "}
                      {shown(f.remediation.dueDate)}
                    </p>
                    {f.remediation.overdue && <Overdue />}
                  </>
                ) : f.fixable && creates ? (
                  <Link to={`${encodeURIComponent(f.findingId)}/measure`} aria-label={`Plan a measure for ${f.requirementId}`}>
                    Plan a measure
                  </Link>
                ) : f.fixable ? (
                  "None"
                ) : (
                  <span className="hint">Needs a decision, not a measure</span>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export const Overdue = () => (
  <p>
    <strong>Overdue</strong>
  </p>
);

function Measures() {
  const id = encodeId(useParams().assessmentId);
  const pages: Pages<Measure> = usePages<Measure>(`/assessments/${id}/remediations`);
  return (
    <section aria-labelledby="measures">
      <h2 id="measures">Measures</h2>
      <PagedList pages={pages} empty="There are no measures yet.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Measures by due date</caption>
              <thead>
                <tr>
                  <th scope="col">Requirement</th>
                  <th scope="col">State</th>
                  <th scope="col">Priority</th>
                  <th scope="col">Responsible</th>
                  <th scope="col">Due</th>
                </tr>
              </thead>
              <tbody>
                {items.map((m) => (
                  <tr key={m.remediationId}>
                    <th scope="row">
                      <Link to={`../measures/${m.remediationId}`}>{m.requirementId}</Link> {m.title}
                    </th>
                    <td>{label(m.status)}</td>
                    <td>{label(m.priority)}</td>
                    <td>{m.ownedByMe ? "You" : (m.owner ?? "Somebody who is no longer known")}</td>
                    <td>
                      {shown(m.dueDate)}
                      {m.overdue && <Overdue />}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </PagedList>
    </section>
  );
}
