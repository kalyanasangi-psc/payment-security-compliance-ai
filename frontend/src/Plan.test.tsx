import { cleanup, screen } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { accessible, core, open } from "./test/page";
import { money } from "./ui/money";

const MONTH = {
  schemaVersion: "1.0",
  period: "2026-12",
  note: "This is not an invoice. The plan and its prices are invented samples.",
  sample: true,
  currency: "USD",
  lines: [
    { kind: "plan", label: "Starter", planId: "starter", planVersion: 1, packId: null, days: 10, daysInMonth: 31, monthlyPriceCents: 19900, trial: false, amountCents: 6419 },
    { kind: "standard", label: "Sample standard", planId: "starter", planVersion: 1, packId: "sds-1", days: 10, daysInMonth: 31, monthlyPriceCents: 9900, trial: true, amountCents: 0 },
  ],
  totalCents: 6419,
  usage: { aiCostMicros: 1_500_000, aiTokens: 10, evidenceBytes: 2048, assessments: 2 },
};
const PLAN = {
  plan: {
    planId: "starter",
    planVersion: 1,
    name: "Starter",
    sample: true,
    currency: "USD",
    priceCents: 19900,
    standardPriceCents: 9900,
    trial: false,
    startsAt: "2026-12-01T10:00:00Z",
    endsOn: "2026-12-10",
    ended: true,
  },
  standards: [{ packId: "sds-1", name: "Sample standard", bookedAt: "2026-12-01T10:00:00Z" }],
  thisMonth: MONTH,
};
const closed = {
  items: [{ statementId: "s-1", closedAt: "2026-12-01T01:00:00Z", contentSha256: "cd".repeat(32), content: { ...MONTH, period: "2026-11" } }],
  nextCursor: null,
};

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it("shows the ended plan, the amounts and the closed months, and that it is no invoice", async () => {
  core("org_admin", { "GET /plan": { json: PLAN }, "GET /statements": { json: closed } });
  open("/administration/plan");
  expect(await screen.findByText(/Nothing new can be started/)).toBeTruthy();
  expect(screen.getAllByText(/This is not an invoice/).length).toBeGreaterThan(0);
  expect(screen.getAllByText("USD 64.19").length).toBeGreaterThan(0);
  expect(await screen.findByText(/2026-11: USD 64\.19/)).toBeTruthy();
  await accessible();
});

it("shows a company without a plan, and a manager no closed months", async () => {
  const calls = core("compliance_manager", { "GET /plan": { json: { plan: null, standards: [], thisMonth: null } } });
  open("/administration/plan");
  expect(await screen.findByText(/has no plan/)).toBeTruthy();
  expect(calls.calls.some((c) => c.path === "/statements")).toBe(false);
});

it("writes cents exactly", () => {
  expect(money(5, "USD")).toBe("USD 0.05");
  expect(money(19900, "USD")).toBe("USD 199.00");
});
