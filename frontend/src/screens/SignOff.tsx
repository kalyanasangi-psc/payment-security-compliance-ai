import { useState } from "react";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { Failure, Load, Reasons } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { encodeId } from "./ids";

type Report = Schemas["ReportDetail"]["report"];
type Standing = Schemas["AssessorStanding"];

/** A date without a time is a day everywhere, not midnight in one time zone. */
const day = (date: string) => new Date(`${date}T00:00:00Z`).toLocaleDateString(undefined, { timeZone: "UTC" });

/** The sign-off of an outside assessor, or what is still missing for it. */
export function SignOff({ report: r, reload }: { report: Report; reload: () => void }) {
  if (r.signOff === null && !r.maySignOff) return null;
  return (
    <section aria-labelledby="sign-off">
      <h2 id="sign-off">Sign-off by a qualified assessor</h2>
      {r.signOff === null ? <Prepare report={r} reload={reload} /> : <Signed of={r.signOff} />}
    </section>
  );
}

function Signed({ of: s }: { of: Schemas["SignOff"] }) {
  return (
    <>
      <p>
        Signed off by {s.by}, {new Date(s.at).toLocaleString()}. This is no certification.
      </p>
      <p>
        Qualification as recorded that day: {s.qualification}, checked until {day(s.qualifiedUntil)}.
      </p>
      {s.sample && <p className="warning">The standard and the qualification are invented samples.</p>}
      {!s.applies && (
        <p className="warning">
          Results have changed since then. The sign-off holds only for the results shown here, not for the present ones.
        </p>
      )}
    </>
  );
}

function Prepare({ report: r, reload }: { report: Report; reload: () => void }) {
  const base = `/assessments/${encodeId(r.assessmentId)}`;
  const standing = useLoad<Standing>(`${base}/assessor-standing`);
  return (
    <Load of={standing}>
      {(s) => {
        const missing = s.missing.filter((m) => m !== "NO_DECLARATION");
        return (
          <>
            {s.qualification && (
              <p>
                Your recorded qualification: {s.qualification.text}, checked until {day(s.qualification.verifiedUntil)}
                {s.qualification.sample && " (an invented sample)"}.
              </p>
            )}
            {s.declaredAt === null ? (
              <Declare path={`${base}/independence-declaration`} standing={s} done={standing.reload} />
            ) : (
              <p>You declared your independence on {new Date(s.declaredAt).toLocaleDateString()}.</p>
            )}
            {missing.length > 0 && (
              <>
                <h3>Still missing</h3>
                <Reasons of={missing.map((code) => ({ code, message: code }))} />
                {s.undecided > 0 && <p>Requirements without a decided result: {s.undecided}</p>}
              </>
            )}
            {s.missing.length === 0 && (
              <PasskeyForm
                title="Sign off these results"
                statement={`I reviewed exactly the results that “${r.title}” of ${new Date(r.createdAt).toLocaleString()} shows, and I sign them off. This is no certification.`}
                path={`/reports/${encodeId(r.reportId)}/sign-off`}
                body={{ contentSha256: r.contentSha256 }}
                terms={{ approval: { action: "signOffReport", resourceType: "report", resourceId: r.reportId } }}
                onDone={reload}
              />
            )}
          </>
        );
      }}
    </Load>
  );
}

function Declare({ path, standing: s, done }: { path: string; standing: Standing; done: () => void }) {
  const [agreed, setAgreed] = useState(false);
  const { submit, busy, error } = useSubmit(path, done, { put: true });
  return (
    <form
      className="panel"
      aria-label="Independence"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ declarationVersion: s.declarationVersion, assessmentVersionNo: s.assessmentVersionNo });
      }}
    >
      <p className="written">{s.declarationText}</p>
      <label className="choice">
        <input
          type="checkbox"
          required
          checked={agreed}
          onChange={(e) => {
            setAgreed(e.target.checked);
          }}
        />
        I declare this for this assessment
      </label>
      {error && <Failure error={error} />}
      <button type="submit" aria-disabled={busy}>
        Declare independence
      </button>
    </form>
  );
}
