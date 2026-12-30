import type { Schemas } from "../api/client";
import { useLoad, usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { money } from "../ui/money";
import { Load, PagedList, ScreenTitle } from "../ui/parts";
import { bytes } from "./Usage";

type Statement = Schemas["StatementContent"];
type Closed = Schemas["StatementPage"]["items"][number];

/** A date without a time is a day everywhere, not midnight in one time zone. */
const day = (date: string) => new Date(`${date}T00:00:00Z`).toLocaleDateString(undefined, { timeZone: "UTC" });

/** The company's plan, what this month has cost and the closed months. Nothing is paid here. */
export function Plan() {
  const plan = useLoad<Schemas["Plan"]>("/plan");
  const membership = useMembership();
  return (
    <>
      <ScreenTitle>Plan and statements</ScreenTitle>
      <Load of={plan}>
        {(p) => (
          <>
            <Current of={p} />
            <h2>Booked standards</h2>
            {p.standards.length === 0 ? (
              <p>No standard is booked.</p>
            ) : (
              <ul>
                {p.standards.map((s) => (
                  <li key={s.packId}>
                    {s.name}, since {new Date(s.bookedAt).toLocaleDateString()}
                  </li>
                ))}
              </ul>
            )}
            <h2>This month up to today</h2>
            {p.thisMonth === null ? <p>Without a plan there is no statement.</p> : <Amounts of={p.thisMonth} />}
          </>
        )}
      </Load>
      {may(membership, "listStatements") && <ClosedMonths />}
    </>
  );
}

function Current({ of }: { of: Schemas["Plan"] }) {
  const { plan } = of;
  if (plan === null) {
    return <p>The company has no plan. The general limits under “Usage and limits” apply.</p>;
  }
  return (
    <>
      {plan.ended && (
        <p className="warning">
          The plan has ended. Nothing new can be started. Everything there can still be read, reviewed, finished and
          reported.
        </p>
      )}
      <dl>
        <dt>Plan</dt>
        <dd>
          {plan.name}
          {plan.trial && " (trial, free of charge)"}
          {plan.sample && <p className="hint">An invented plan with invented prices.</p>}
        </dd>
        <dt>Price</dt>
        <dd>
          {money(plan.priceCents, plan.currency)} a month, and {money(plan.standardPriceCents, plan.currency)} for each
          booked standard
        </dd>
        <dt>Since</dt>
        <dd>{new Date(plan.startsAt).toLocaleDateString()}</dd>
        <dt>Last day</dt>
        <dd>{plan.endsOn === null ? "No end" : day(plan.endsOn)}</dd>
      </dl>
      <p className="hint">The plan and the booked standards are changed by whoever operates the platform.</p>
    </>
  );
}

function Amounts({ of: s }: { of: Statement }) {
  return (
    <>
      <p>
        <strong>{s.note}</strong>
      </p>
      <div className="scroll">
        <table>
          <caption>Statement for {s.period}</caption>
          <thead>
            <tr>
              <th scope="col">What</th>
              <th scope="col">Days</th>
              <th scope="col">Price a month</th>
              <th scope="col">Amount</th>
            </tr>
          </thead>
          <tbody>
            {s.lines.map((l, n) => (
              <tr key={n}>
                <th scope="row">
                  {l.label}
                  {l.trial && <p className="hint">Trial, free of charge</p>}
                </th>
                <td>
                  {l.days} of {l.daysInMonth}
                </td>
                <td>{money(l.monthlyPriceCents, s.currency)}</td>
                <td>{money(l.amountCents, s.currency)}</td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            <tr>
              <th scope="row">Total</th>
              <td />
              <td />
              <td>{money(s.totalCents, s.currency)}</td>
            </tr>
          </tfoot>
        </table>
      </div>
      <p className="hint">
        Used in this month, included in the plan: ${(s.usage.aiCostMicros / 1_000_000).toFixed(2)} of AI,{" "}
        {bytes(s.usage.evidenceBytes)} of evidence, {s.usage.assessments.toLocaleString()} new assessments.
      </p>
    </>
  );
}

function ClosedMonths() {
  const pages = usePages<Closed>("/statements");
  return (
    <>
      <h2>Closed months</h2>
      <PagedList pages={pages} empty="No month has been closed yet.">
        {(items) =>
          items.map((s) => (
            <details key={s.statementId}>
              <summary>
                {s.content.period}: {money(s.content.totalCents, s.content.currency)}
              </summary>
              <Amounts of={s.content} />
              <p className="hint">
                Closed on {new Date(s.closedAt).toLocaleDateString()} and never changed since. Checksum (SHA-256):{" "}
                <span className="code">{s.contentSha256}</span>
              </p>
            </details>
          ))
        }
      </PagedList>
    </>
  );
}
