import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll } from "../api/hooks";
import { label } from "../ui/labels";
import { Load, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Status = Schemas["requirementStatus"];

/** The values that occur, so that nobody filters for something that is not there. */
function present(all: Status[], of: "applicability" | "finding") {
  return [...new Set(all.map((s) => s[of]))].map((value) => ({ value, text: label(value) }));
}

export function Requirements() {
  const id = encodeId(useParams().assessmentId);
  const all = useAll<Status>(`/assessments/${id}/requirements`);
  const [applicability, setApplicability] = useState("");
  const [finding, setFinding] = useState("");
  return (
    <>
      <ScreenTitle>Requirements</ScreenTitle>
      <Load of={all}>
        {(statuses) => {
          const shown = statuses.filter(
            (s) =>
              (applicability === "" || s.applicability === applicability) && (finding === "" || s.finding === finding),
          );
          return (
            <>
              <div className="filters">
                <SelectField
                  label="Applicability"
                  value={applicability}
                  empty="All"
                  options={present(statuses, "applicability")}
                  onChange={setApplicability}
                />
                <SelectField
                  label="Finding"
                  value={finding}
                  empty="All"
                  options={present(statuses, "finding")}
                  onChange={setFinding}
                />
              </div>
              <p role="status">
                {shown.length} of {statuses.length} requirements
              </p>
              <div className="scroll">
                <table>
                  <caption className="visually-hidden">Requirements of the compliance pack</caption>
                  <thead>
                    <tr>
                      <th scope="col">Requirement</th>
                      <th scope="col">Applicability</th>
                      <th scope="col">Evidence</th>
                      <th scope="col">Finding</th>
                    </tr>
                  </thead>
                  <tbody>
                    {shown.map((s) => (
                      <tr key={s.requirementId}>
                        <th scope="row">
                          <Link to={encodeId(s.requirementId)}>
                            {s.requirementId} {s.title}
                          </Link>
                          {s.critical && <p className="hint">Critical</p>}
                        </th>
                        <td>{label(s.applicability)}</td>
                        <td>{label(s.evidenceCollection)}</td>
                        <td>{label(s.finding)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </>
          );
        }}
      </Load>
    </>
  );
}
