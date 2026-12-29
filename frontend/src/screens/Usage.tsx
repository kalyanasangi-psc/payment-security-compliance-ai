import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { Load, ScreenTitle } from "../ui/parts";

type Limit = Schemas["Usage"]["limits"][number];

const NAMES: Record<Limit["quota"], string> = {
  ai_cost: "AI cost this month",
  ai_runs: "AI runs at the same time",
  storage: "Stored evidence",
  assessments: "Open assessments",
};

const dollars = (micros: number) => `$${(micros / 1_000_000).toFixed(2)}`;

export function bytes(n: number): string {
  if (n < 1000) return `${String(n)} bytes`;
  const units = ["KB", "MB", "GB", "TB"];
  let value = n / 1024;
  let unit = 0;
  while (value >= 1000 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit] ?? ""}`;
}

function amount(quota: Limit["quota"], n: number): string {
  if (quota === "ai_cost") return dollars(n);
  return quota === "storage" ? bytes(n) : n.toLocaleString();
}

function state(l: Limit): string {
  if (l.used >= l.limit) return "Limit reached";
  return l.used >= l.limit * 0.8 ? "Nearly reached" : "Within the limit";
}

/** What the company uses and may use. The limits are set by whoever operates the platform. */
export function Usage() {
  const usage = useLoad<Schemas["Usage"]>("/usage");
  return (
    <>
      <ScreenTitle>Usage and limits</ScreenTitle>
      <p>
        A limit only stops something new. Everything that is there can still be read, reviewed and reported. The limits
        cannot be changed here.
      </p>
      <Load of={usage}>
        {(u) => (
          <>
            <div className="scroll">
              <table>
                <caption>Limits of the company</caption>
                <thead>
                  <tr>
                    <th scope="col">What</th>
                    <th scope="col">Used</th>
                    <th scope="col">Limit</th>
                    <th scope="col">State</th>
                  </tr>
                </thead>
                <tbody>
                  {u.limits.map((l) => (
                    <tr key={l.quota}>
                      <th scope="row">{NAMES[l.quota]}</th>
                      <td>{amount(l.quota, l.used)}</td>
                      <td>{amount(l.quota, l.limit)}</td>
                      <td>
                        {state(l)}
                        {l.resetsAt && (
                          <p className="hint">Starts again on {new Date(l.resetsAt).toLocaleDateString()}</p>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <p className="hint">
              The AI cost includes what running AI help may still use. Requests per minute: at most{" "}
              {u.requestsPerMinutePerson.toLocaleString()} for each person and{" "}
              {u.requestsPerMinuteCompany.toLocaleString()} for the company.
            </p>
            <div className="scroll">
              <table>
                <caption>By month</caption>
                <thead>
                  <tr>
                    <th scope="col">Month</th>
                    <th scope="col">AI cost</th>
                    <th scope="col">AI tokens</th>
                    <th scope="col">Evidence accepted</th>
                    <th scope="col">Assessments created</th>
                  </tr>
                </thead>
                <tbody>
                  {u.months.map((m) => (
                    <tr key={m.month}>
                      <th scope="row">{m.month}</th>
                      <td>{dollars(m.aiCostMicros)}</td>
                      <td>{m.aiTokens.toLocaleString()}</td>
                      <td>{bytes(m.evidenceBytes)}</td>
                      <td>{m.assessments.toLocaleString()}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </>
        )}
      </Load>
    </>
  );
}
