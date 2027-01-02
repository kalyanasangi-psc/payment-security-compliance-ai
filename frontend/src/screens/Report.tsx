import { useState } from "react";
import { useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { reportLabel } from "../ui/labels";
import { Failure, Load, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { since } from "./Reports";
import { SignOff } from "./SignOff";

type Detail = Schemas["ReportDetail"];
type Section = Schemas["ReportContent"]["sections"][number];
type Field = Schemas["ReportField"];

const FORMATS: Record<string, string> = { pdf: "PDF", xlsx: "Excel", json: "JSON" };

/** A report as it was made: the same content as in its files. */
export function Report() {
  const id = encodeId(useParams().reportId);
  const report = useLoad<Detail>(`/reports/${id}`);
  return (
    <>
      {report.status === "failed" && <ScreenTitle>Report</ScreenTitle>}
      <Load of={report}>
        {(d) => (
          <>
            <ScreenTitle>{d.content.title}</ScreenTitle>
            <p>
              <strong>{reportLabel(d.report)}.</strong> {d.statement}
            </p>
            <Standing report={d.report} />
            <ul className="downloads">
              {d.report.formats.map((format) => (
                <li key={format}>
                  <a href={`/api/v1/reports/${id}/content?format=${format}`} download>
                    Download {FORMATS[format] ?? format}
                  </a>
                </li>
              ))}
            </ul>
            <Approval report={d.report} reload={report.reload} />
            <SignOff report={d.report} reload={report.reload} />
            <h2>About this report</h2>
            <Fields of={d.content.about} />
            <h2>Limitations</h2>
            <ul>
              {d.content.limitations.map((l) => (
                <li key={l}>{l}</li>
              ))}
            </ul>
            {d.content.sections.map((s) => (
              <Part key={s.sectionId} section={s} />
            ))}
          </>
        )}
      </Load>
    </>
  );
}

function Standing({ report: r }: { report: Detail["report"] }) {
  if (!r.earlierVersion && !r.resultsChanged) return null;
  return (
    <p className="warning">
      {r.earlierVersion ? `${since(r)}.` : "The results have changed since this report was created."} This report still shows
      what was recorded then.
    </p>
  );
}

function Approval({ report: r, reload }: { report: Detail["report"]; reload: () => void }) {
  const [asked, setAsked] = useState(false);
  const { submit, busy, error } = useSubmit(`/reports/${encodeId(r.reportId)}/approval-requests`, () => {
    setAsked(true);
    reload();
  });
  const { state, by, at } = r.approval;
  return (
    <section aria-labelledby="review">
      <h2 id="review">Review by a second person</h2>
      <p role="status">{asked && state === "pending" ? "The review was asked for." : ""}</p>
      {state === "none" && <p>Nobody has reviewed this report yet.</p>}
      {state === "pending" && <p>The report is waiting under Reviews for somebody who did not create it or ask for it.</p>}
      {state === "rejected" && <p>A reviewer rejected this report.</p>}
      {state === "approved" && (
        <p>
          Approved by {by ?? "somebody who is no longer known"}
          {at !== null && `, ${new Date(at).toLocaleString()}`}
        </p>
      )}
      {error && <Failure error={error} />}
      {r.mayRequestApproval && (
        <button type="button" aria-disabled={busy} onClick={() => void (busy || submit({}))}>
          Ask for a review
        </button>
      )}
    </section>
  );
}

function Fields({ of }: { of: Field[] }) {
  if (of.length === 0) return null;
  return (
    <dl>
      {of.map((f) => (
        <div key={`${f.name} ${f.label}`} className="pair">
          <dt>{f.label}</dt>
          <dd className="written">{f.value}</dd>
        </div>
      ))}
    </dl>
  );
}

function Part({ section: s }: { section: Section }) {
  const id = `section-${s.sectionId}`;
  return (
    <section aria-labelledby={id} className={s.sectionId === "platform.ai-text" ? "ai" : undefined}>
      <h2 id={id}>{s.title}</h2>
      {s.notes.map((n) => (
        <p key={n}>{n}</p>
      ))}
      <Fields of={s.fields} />
      {s.table && (
        <div className="scroll">
          <table>
            <caption className="visually-hidden">{s.title}</caption>
            <thead>
              <tr>
                {s.table.columns.map((c) => (
                  <th key={c.name} scope="col">
                    {c.label}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {s.table.rows.map((row, n) => (
                <tr key={n}>
                  {row.map((cell, i) =>
                    i === 0 ? (
                      <th key={i} scope="row">
                        {cell}
                      </th>
                    ) : (
                      <td key={i} className="written">
                        {cell}
                      </td>
                    ),
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {s.items.map((item, n) => (
        <div key={n} className="panel">
          <h3>{item.title}</h3>
          <Fields of={item.fields} />
        </div>
      ))}
    </section>
  );
}
