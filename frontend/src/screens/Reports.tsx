import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { reportLabel } from "../ui/labels";
import { Failure, PagedList, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Item = Schemas["Report"];

const TYPES: { value: Item["reportType"]; text: string }[] = [
  { value: "compliance_gap_assessment", text: "Gap assessment: results of all requirements, gaps and evidence" },
  { value: "remediation_plan", text: "Remediation plan: all measures" },
  { value: "requirement_applicability_matrix", text: "Applicability matrix: which requirements apply" },
  { value: "scope_assessment", text: "Scope: components in and out of scope" },
  { value: "security_test_requirement", text: "Security tests: what the standard asks for and what is known" },
  { value: "executive_management", text: "Management summary" },
];

/** Every report of the assessment. A report is a copy of the results and never changes. */
export function Reports() {
  const id = encodeId(useParams().assessmentId);
  const reads = may(useMembership(), "listFindings");
  if (!reads) {
    return (
      <>
        <ScreenTitle>Reports</ScreenTitle>
        <p>Your role does not see reports.</p>
      </>
    );
  }
  return <All id={id} />;
}

function All({ id }: { id: string }) {
  const pages = usePages<Item>(`/assessments/${id}/reports`);
  const first = pages.first.status === "ready" ? (pages.first.data as Schemas["ReportPage"]) : undefined;
  return (
    <>
      <ScreenTitle>Reports</ScreenTitle>
      <p>
        <strong>Internal readiness, not a certification.</strong> A report is a copy of the results at one moment. It never
        changes; for newer results create a new report.
      </p>
      {first?.mayCreate && <Create id={id} />}
      <PagedList pages={pages} empty="There are no reports yet.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Reports, newest first</caption>
              <thead>
                <tr>
                  <th scope="col">Report</th>
                  <th scope="col">Label</th>
                  <th scope="col">Created</th>
                  <th scope="col">Results since then</th>
                </tr>
              </thead>
              <tbody>
                {items.map((r) => (
                  <tr key={r.reportId}>
                    <th scope="row">
                      <Link to={r.reportId}>{r.title}</Link>
                    </th>
                    <td>
                      {reportLabel(r)}
                      {r.approval.state === "pending" && <p className="hint">Waiting for a review</p>}
                    </td>
                    <td>
                      {new Date(r.createdAt).toLocaleString()}
                      <p className="hint">Version {r.assessmentVersionNo}</p>
                    </td>
                    <td>{since(r)}</td>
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

export function since(report: Item): string {
  if (report.earlierVersion) return "The assessment has a newer version";
  return report.resultsChanged ? "Changed" : "Unchanged";
}

function Create({ id }: { id: string }) {
  const [type, setType] = useState("");
  const navigate = useNavigate();
  const { singleAssessments } = useMembership();
  const types = singleAssessments ? TYPES.filter((t) => t.value !== "security_test_requirement") : TYPES;
  const { submit, busy, error } = useSubmit<{ reportId: string }>(`/assessments/${id}/reports`, (created) => {
    void navigate(created.reportId);
  });
  return (
    <form
      aria-label="New report"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ reportType: type });
      }}
    >
      <SelectField label="Kind of report" value={type} options={types} onChange={setType} />
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        {busy ? "Creating…" : "Create report"}
      </button>
    </form>
  );
}
