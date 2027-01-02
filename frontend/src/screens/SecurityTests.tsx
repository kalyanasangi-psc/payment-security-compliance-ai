import { useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, useSubmit, type Loaded } from "../api/hooks";
import { may, useMembership } from "../session";
import { Choices, DateField, Failure, Load, NumberField, ScreenTitle, SelectField, TextArea } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { TestRuns } from "../ui/TestRuns";
import { encodeId } from "./ids";

type Tests = Schemas["RequiredTests"];
type Test = Schemas["RequiredTest"];
type Plan = Schemas["TestPlan"];
type Target = Plan["targets"][number];
type Proof = Schemas["OwnershipProof"];

const STATES: Record<Test["state"], string> = {
  not_needed: "Not needed",
  planned: "Needed, not planned yet",
  awaiting_authorization: "Planned, not permitted yet",
  authorized: "Permitted",
  running: "Running",
  pending_results: "Done; its result is being checked",
  completed: "Done; a person says what the result shows",
  blocked: "Cannot be done",
};

const PERMISSION: Record<NonNullable<Plan["authorization"]>["state"], string> = {
  signed: "Signed, waiting for the approval of a third person",
  approved: "Permitted",
  rejected: "The approval was refused",
  revoked: "Withdrawn",
  superseded: "Ended, because the plan was changed",
  expired: "No longer valid",
};

const PROOFS: Record<Target["proofStatus"], string> = {
  missing: "Not proven yet",
  pending: "Not checked yet",
  verified: "Proven",
  failed: "The file was not found, or it holds something else",
  expired: "The proof is too old",
};

const CANNOT_SIGN: Record<NonNullable<Plan["signRefusal"]>, string> = {
  not_signatory: "Two administrators have to name you as the person who signs, under Administration, People.",
  author: "You wrote this plan or changed it, so somebody else has to sign it.",
  closed: "The plan cannot be signed any more.",
  blocked_test: "The plan contains a test that cannot be done or is not needed any more. Change the plan first.",
  proof_missing: "Control over the website has to be proven first.",
  window_over: "The time window is over. Change the plan first.",
  signed: "The plan is signed.",
};

const ATTRIBUTES: Record<Test["attributes"][number]["name"], string> = {
  objective: "Goal",
  targets: "Systems",
  methodology: "Method",
  frequency: "How often",
  tools: "Tools",
  network_perspective: "From which network",
  credentials: "Access data needed",
  prerequisites: "Needed beforehand",
  automation_feasibility: "Can be automated",
  tester_qualifications: "Qualification of the tester",
  existing_coverage: "Done already",
  authorization: "Permission needed",
  laboratory_involvement: "Laboratory",
  retesting: "Repeat",
};
const CODED = new Set<string>([
  "frequency",
  "network_perspective",
  "credentials",
  "automation_feasibility",
  "authorization",
  "laboratory_involvement",
]);

function said(a: Test["attributes"][number]): string {
  if (a.values.includes("none_by_platform")) {
    return "None by this platform. Test reports from elsewhere are not compared yet.";
  }
  if (a.values.length === 0) return "Unknown";
  return a.values.map((v) => (CODED.has(a.name) ? v.replaceAll("_", " ") : v)).join("; ");
}

/** What is known about a test. What nobody has said is named as unknown (FR-STP-02). */
function Known({ test }: { test: Test }) {
  return (
    <details>
      <summary>What is known about this test</summary>
      <dl>
        {test.attributes.map((a) => (
          <div key={a.name} className="pair">
            <dt>{ATTRIBUTES[a.name]}</dt>
            <dd>{said(a)}</dd>
          </div>
        ))}
      </dl>
    </details>
  );
}

const BLOCKS = [
  { value: "no_access", text: "The system cannot be reached" },
  { value: "no_authorization", text: "The owner of the system does not permit it" },
  { value: "other", text: "Something else" },
];

/** The date where the person is, as a date field wants it. */
function dateOf(time: Date): string {
  const two = (n: number) => String(n).padStart(2, "0");
  return `${String(time.getFullYear())}-${two(time.getMonth() + 1)}-${two(time.getDate())}`;
}
const day = (offset: number) => dateOf(new Date(Date.now() + offset * 86_400_000));
const when = (time: string) => new Date(time).toLocaleString();

/** Which security tests an assessment needs, their plan, and who permitted it. */
export function SecurityTests() {
  const id = encodeId(useParams().assessmentId);
  const tests = useLoad<Tests>(`/assessments/${id}/required-tests`);
  const plans = useLoad<Plan[]>(`/assessments/${id}/test-plans`);
  const [planning, setPlanning] = useState(false);
  const [done, setDone] = useState("");
  const refresh = (text: string) => {
    setDone(text);
    setPlanning(false);
    tests.reload();
    plans.reload();
  };
  return (
    <>
      <ScreenTitle>Tests</ScreenTitle>
      <p>
        The compliance pack says which security tests are needed. Only harmless tests can be planned. A test that finds
        nothing does not prove compliance, and it replaces neither the scan of an approved vendor (ASV) nor a penetration
        test.
      </p>
      <p role="status">{done}</p>
      <Load of={tests}>
        {(needed) => (
          <>
            <Needed tests={needed} assessmentId={id} changed={refresh} />
            <Load of={plans}>
              {(all) => (
                <PlanPart
                  plan={all[0]}
                  tests={needed}
                  assessmentId={id}
                  planning={planning}
                  setPlanning={setPlanning}
                  changed={refresh}
                  settled={tests.reload}
                />
              )}
            </Load>
          </>
        )}
      </Load>
      <StopEverything done={refresh} />
    </>
  );
}

function Needed({ tests, assessmentId, changed }: { tests: Tests; assessmentId: string; changed: (text: string) => void }) {
  const [blocking, setBlocking] = useState("");
  const [showAll, setShowAll] = useState(false);
  const needed = tests.items.filter((t) => t.state !== "not_needed");
  const others = tests.items.length - needed.length;
  const shown = showAll ? tests.items : needed;
  return (
    <>
      <h2>What is needed</h2>
      {needed.length === 0 && <p>This assessment needs no security test.</p>}
      <ul className="entries">
        {shown.map((t) => (
          <li key={t.testId}>
            <p>
              <strong>{t.objective}</strong>
            </p>
            <p>
              {STATES[t.state]}
              {t.toolName !== null && `; done with: ${t.toolName}`}
            </p>
            {t.blockedReason !== null && <p className="written">{t.blockedReason}</p>}
            <p className="hint">
              {t.testId}, for {t.requirementIds.join(", ")}
              {t.frequency !== "" && `, ${t.frequency}`}
              {t.limitations !== "" && `. ${t.limitations}`}
            </p>
            <Known test={t} />
            {tests.mayPlan && t.state === "blocked" && t.blockedCode !== "tool_not_enabled" && (
              <Unblock test={t} assessmentId={assessmentId} changed={changed} />
            )}
            {tests.mayPlan &&
              !["blocked", "not_needed"].includes(t.state) &&
              (blocking === t.testId ? (
                <Block
                  test={t}
                  assessmentId={assessmentId}
                  changed={(text) => {
                    setBlocking("");
                    changed(text);
                  }}
                  close={() => {
                    setBlocking("");
                  }}
                />
              ) : (
                <button
                  type="button"
                  aria-label={`This test cannot be done: ${t.testId}`}
                  onClick={() => {
                    setBlocking(t.testId);
                  }}
                >
                  This test cannot be done
                </button>
              ))}
          </li>
        ))}
      </ul>
      {others > 0 && !showAll && (
        <button
          type="button"
          onClick={() => {
            setShowAll(true);
          }}
        >
          Show also the {others} not needed
        </button>
      )}
    </>
  );
}

interface TestChange {
  test: Test;
  assessmentId: string;
  changed: (text: string) => void;
}
const blockPath = (p: TestChange) => `/assessments/${p.assessmentId}/required-tests/${encodeId(p.test.testId)}/block`;

function Unblock(props: TestChange) {
  const { submit, busy, error } = useSubmit(
    blockPath(props),
    () => {
      props.changed("The test is needed again.");
    },
    { put: true },
  );
  return (
    <>
      <button
        type="button"
        aria-label={`The test can be done after all: ${props.test.testId}`}
        aria-disabled={busy}
        onClick={() => {
          if (!busy) void submit({ blocked: false });
        }}
      >
        It can be done after all
      </button>
      {error && <Failure error={error} />}
    </>
  );
}

function Block(props: TestChange & { close: () => void }) {
  const [code, setCode] = useState("");
  const [reason, setReason] = useState("");
  const { submit, busy, error } = useSubmit(
    blockPath(props),
    () => {
      props.changed("Recorded. The test does not count as done.");
    },
    { put: true },
  );
  return (
    <form
      className="panel"
      aria-label={`Why ${props.test.testId} cannot be done`}
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ blocked: true, reasonCode: code, reason: reason.trim() });
      }}
    >
      <p>
        The requirement cannot be satisfied while its test cannot be done.
        {props.test.inPlan && " A permission for the plan ends, because it covers this test."}
      </p>
      <SelectField label="Why" value={code} options={BLOCKS} onChange={setCode} />
      <TextArea label="Explain it" maxLength={1000} value={reason} onChange={setReason} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save
      </button>{" "}
      <button type="button" onClick={props.close}>
        Cancel
      </button>
    </form>
  );
}

function PlanPart(props: {
  plan: Plan | undefined;
  tests: Tests;
  assessmentId: string;
  planning: boolean;
  setPlanning: (on: boolean) => void;
  changed: (text: string) => void;
  settled: () => void;
}) {
  const { plan, tests, planning, setPlanning } = props;
  const possible = tests.items.filter((t) => !["not_needed", "blocked"].includes(t.state));
  const mayPlan = tests.mayPlan && possible.length > 0 && tests.targets.length > 0;
  return (
    <>
      <h2>Test plan</h2>
      {!plan && !planning && <p>There is no plan yet.</p>}
      {!plan && tests.mayPlan && tests.targets.length === 0 && (
        <p className="hint">There is nothing to test here: the practice website does not run on this platform.</p>
      )}
      {planning ? (
        <PlanForm {...props} possible={possible} />
      ) : (
        <>
          {plan && <PlanView plan={plan} mayPlan={tests.mayPlan} assessmentId={props.assessmentId} changed={props.changed} />}
          {plan?.authorization && (
            <TestRuns key={plan.testPlanId} plan={plan} tests={tests.items} settled={props.settled} />
          )}
          {mayPlan && (
            <button
              type="button"
              className={plan ? undefined : "primary"}
              onClick={() => {
                setPlanning(true);
              }}
            >
              {plan ? "Change the plan" : "Plan the tests"}
            </button>
          )}
        </>
      )}
    </>
  );
}

function PlanForm(props: {
  plan: Plan | undefined;
  tests: Tests;
  possible: Test[];
  assessmentId: string;
  setPlanning: (on: boolean) => void;
  changed: (text: string) => void;
}) {
  const { plan, possible, tests } = props;
  const [chosen, setChosen] = useState(() =>
    plan ? plan.tests.map((t) => t.testId).filter((id) => possible.some((p) => p.testId === id)) : possible.map((t) => t.testId),
  );
  const [profiles, setProfiles] = useState<Record<string, string>>(() =>
    Object.fromEntries([
      ...possible.map((t) => [t.testId, t.profiles[0]?.profileId ?? ""]),
      ...(plan?.tests ?? []).map((t) => [t.testId, t.profileId]),
    ]),
  );
  const [targets, setTargets] = useState(tests.targets);
  const [from, setFrom] = useState(plan ? dateOf(new Date(plan.window.notBefore)) : day(0));
  const [until, setUntil] = useState(plan ? dateOf(new Date(plan.window.notAfter)) : day(7));
  const [rate, setRate] = useState(String(plan?.limits.requestsPerSecond ?? 2));
  const [requests, setRequests] = useState(String(plan?.limits.maxRequests ?? 500));
  const [minutes, setMinutes] = useState(String(plan?.limits.maxMinutes ?? 10));
  const { submit, busy, error } = useSubmit(
    plan ? `/test-plans/${encodeId(plan.testPlanId)}` : `/assessments/${props.assessmentId}/test-plans`,
    () => {
      props.changed(plan ? "The plan was changed. It needs a new signature and approval." : "The plan was saved.");
    },
    plan ? { put: true, etag: plan.etag } : {},
  );
  const ready = chosen.length > 0 && targets.length > 0;
  return (
    <form
      className="panel"
      aria-label="Test plan"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || !ready) return;
        void submit({
          tests: chosen.map((testId) => ({ testId, profileId: profiles[testId] ?? "" })),
          targets,
          // Whole days of the person who plans.
          window: {
            notBefore: new Date(`${from}T00:00:00`).toISOString(),
            notAfter: new Date(`${until}T23:59:59`).toISOString(),
          },
          limits: { requestsPerSecond: Number(rate), maxRequests: Number(requests), maxMinutes: Number(minutes) },
        });
      }}
    >
      {plan?.authorization && ["signed", "approved"].includes(plan.authorization.state) && (
        <p className="warning">A change ends the signature and the approval of this plan.</p>
      )}
      <Choices
        legend="Tests"
        options={possible.map((t) => ({ value: t.testId, text: `${t.testId}: ${t.objective}` }))}
        chosen={chosen}
        onChange={setChosen}
      />
      {possible
        .filter((t) => chosen.includes(t.testId) && t.profiles.length > 1)
        .map((t) => (
          <SelectField
            key={t.testId}
            label={`Kind of test for ${t.testId}`}
            value={profiles[t.testId] ?? ""}
            options={t.profiles.map((p) => ({ value: p.profileId, text: p.profileId }))}
            onChange={(profile) => {
              setProfiles({ ...profiles, [t.testId]: profile });
            }}
          />
        ))}
      <Choices
        legend="What is tested"
        options={tests.targets.map((t) => ({ value: t, text: `${t} (practice website)` }))}
        chosen={targets}
        onChange={setTargets}
      />
      <DateField label="First day" value={from} onChange={setFrom} />
      <DateField label="Last day" value={until} min={from} max={day(89)} onChange={setUntil} />
      <p className="hint">At most 14 days.</p>
      <NumberField label="Requests in a second, at most" min={1} value={rate} onChange={setRate} />
      <NumberField label="Requests in total, at most" min={1} value={requests} onChange={setRequests} />
      <NumberField label="Minutes for one test, at most" min={1} value={minutes} onChange={setMinutes} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy || !ready}>
        Save the plan
      </button>{" "}
      <button
        type="button"
        onClick={() => {
          props.setPlanning(false);
        }}
      >
        Cancel
      </button>
    </form>
  );
}

function PlanView(props: { plan: Plan; mayPlan: boolean; assessmentId: string; changed: (text: string) => void }) {
  const { plan, changed } = props;
  const signer = may(useMembership(), "signTestAuthorization");
  const permission = plan.authorization;
  return (
    <section className="panel" aria-label="The plan">
      <dl>
        <dt>Tests</dt>
        <dd>{plan.tests.map((t) => `${t.testId} (${t.profileId})`).join(", ")}</dd>
        <dt>Time window</dt>
        <dd>
          {when(plan.window.notBefore)} to {when(plan.window.notAfter)}
        </dd>
        <dt>Limits</dt>
        <dd>
          {plan.limits.requestsPerSecond} requests in a second, {plan.limits.maxRequests} in total, {plan.limits.maxMinutes}{" "}
          minutes for one test
        </dd>
        <dt>Last changed</dt>
        <dd>
          {when(plan.updatedAt)}
          {plan.lastAuthor !== null && ` by ${plan.lastAuthor}`} (version {plan.revision})
        </dd>
      </dl>
      <h3>Control over what is tested</h3>
      {plan.targets.map((t) => (
        <TargetPart key={t.target} target={t} plan={plan} mayPlan={props.mayPlan} changed={changed} />
      ))}
      <h3>Permission</h3>
      {permission ? (
        <dl>
          <dt>State</dt>
          <dd>{PERMISSION[permission.state]}</dd>
          <dt>Signed</dt>
          <dd>
            {permission.signedBy ?? "Somebody who is no longer known"}, {when(permission.signedAt)}
          </dd>
          {permission.approvedAt !== null && (
            <>
              <dt>Approved</dt>
              <dd>
                {permission.approvedBy ?? "Somebody who is no longer known"}, {when(permission.approvedAt)}
              </dd>
            </>
          )}
          <dt>Valid until</dt>
          <dd>{when(permission.validUntil)}</dd>
        </dl>
      ) : (
        <p>Nobody has signed the plan yet. One person signs it, and a third person approves it.</p>
      )}
      {permission?.mayRevoke && <Withdraw authorizationId={permission.authorizationId} changed={changed} />}
      {plan.maySign ? (
        <Sign key={plan.etag} plan={plan} assessmentId={props.assessmentId} changed={changed} />
      ) : (
        signer &&
        plan.signRefusal !== null &&
        plan.signRefusal !== "signed" && <p className="hint">{CANNOT_SIGN[plan.signRefusal]}</p>
      )}
    </section>
  );
}

function TargetPart(props: { target: Target; plan: Plan; mayPlan: boolean; changed: (text: string) => void }) {
  const { target: t, changed } = props;
  const start = useSubmit(`/test-plans/${encodeId(props.plan.testPlanId)}/ownership-proofs`, () => {
    changed("Put the file on the website, then let it be checked.");
  });
  const open = t.proof !== null && ["pending", "failed"].includes(t.proofStatus) ? t.proof : null;
  return (
    <div>
      <p>
        <strong>{t.target}</strong>: {PROOFS[t.proofStatus]}
        {t.proof?.expiresAt && t.proofStatus === "verified" && `, valid until ${when(t.proof.expiresAt)}`}
      </p>
      {props.mayPlan && open && <Check proof={open} changed={changed} />}
      {props.mayPlan && t.proofStatus !== "verified" && (
        <button
          type="button"
          aria-disabled={start.busy}
          onClick={() => {
            if (!start.busy) void start.submit({ target: t.target, method: "http_file" });
          }}
        >
          {open ? "Start a new proof" : "Prove control over the website"}
        </button>
      )}
      {start.error && <Failure error={start.error} />}
    </div>
  );
}

function Check({ proof, changed }: { proof: Proof; changed: (text: string) => void }) {
  const { submit, busy, error } = useSubmit<Proof>(
    `/ownership-proofs/${encodeId(proof.ownershipProofId)}/verification`,
    (p) => {
      changed(p.status === "verified" ? "Control over the website is proven." : "The file was not found, or it holds something else.");
    },
  );
  return (
    <>
      <p>Put a file with exactly this content on the website:</p>
      <dl>
        <dt>Address</dt>
        <dd className="written">{proof.location}</dd>
        <dt>Content</dt>
        <dd className="written">{proof.challenge}</dd>
      </dl>
      <p>
        <button
          type="button"
          className="primary"
          aria-disabled={busy}
          onClick={() => {
            if (!busy) void submit({});
          }}
        >
          Check the file
        </button>
      </p>
      {error && <Failure error={error} />}
    </>
  );
}

function Withdraw({ authorizationId, changed }: { authorizationId: string; changed: (text: string) => void }) {
  const { submit, busy, error } = useSubmit(`/test-authorizations/${encodeId(authorizationId)}/revocation`, () => {
    changed("The permission was withdrawn.");
  });
  return (
    <>
      <button
        type="button"
        aria-disabled={busy}
        onClick={() => {
          if (!busy) void submit({});
        }}
      >
        Withdraw the permission
      </button>
      {error && <Failure error={error} />}
    </>
  );
}

function Sign({ plan, assessmentId, changed }: { plan: Plan; assessmentId: string; changed: (text: string) => void }) {
  const uploads: Loaded<Schemas["EvidenceUpload"][]> = useAll(`/assessments/${assessmentId}/evidence-uploads`);
  const [document, setDocument] = useState("");
  const [until, setUntil] = useState(day(30));
  return (
    <PasskeyForm
      title="Sign the plan"
      statement="I am allowed to permit these tests for the owner of the website, and I permit exactly this plan."
      path={`/test-plans/${encodeId(plan.testPlanId)}/authorizations`}
      body={{
        planDigest: plan.planDigest,
        signedDocumentUploadId: document,
        validUntil: until === "" ? "" : new Date(`${until}T23:59:59`).toISOString(),
      }}
      terms={{
        etag: plan.etag,
        approval: { action: "signTestAuthorization", resourceType: "test_plan", resourceId: plan.testPlanId },
      }}
      ready={document !== "" && until !== ""}
      onDone={() => {
        changed("You signed the plan. A third person has to approve it under Reviews.");
      }}
    >
      <Load of={uploads}>
        {(all) => {
          const mine = all.filter((u) => u.uploadedByMe && u.stage === "accepted" && !u.collected && !u.replaced);
          return mine.length === 0 ? (
            <p>
              First <Link to="../evidence/new">upload the signed document</Link> yourself, and wait until its checks have
              passed.
            </p>
          ) : (
            <SelectField
              label="Signed document"
              value={document}
              options={mine.map((u) => ({ value: u.uploadId, text: `${u.fileName ?? "File"}, ${when(u.createdAt)}` }))}
              onChange={setDocument}
            />
          );
        }}
      </Load>
      <p className="hint">The platform does not check whether the document is legally valid.</p>
      <DateField label="Valid until" value={until} min={dateOf(new Date(plan.window.notAfter))} max={day(89)} onChange={setUntil} />
    </PasskeyForm>
  );
}

/** Stopping needs no passkey, but a second click, because it reaches the whole company. */
function StopEverything({ done }: { done: (text: string) => void }) {
  const allowed = may(useMembership(), "emergencyStopTenantTesting");
  const [asking, setAsking] = useState(false);
  const { submit, busy, error } = useSubmit<Schemas["TestingStopped"]>("/testing/emergency-stop", ({ ended, left }) => {
    setAsking(false);
    done(
      left > 0
        ? `NOT everything stopped: ${String(left)} permission(s) could not be ended. Try again now. Ended: ${String(ended)}.`
        : `Stopped. Permissions ended: ${String(ended)}.`,
    );
  });
  if (!allowed) return null;
  return (
    <>
      <h2>Stop everything</h2>
      {asking ? (
        <div className="panel">
          <p>Every permission for security tests in the whole company ends now. Each plan then has to be signed again.</p>
          {error && <Failure error={error} />}
          <button
            type="button"
            className="primary"
            aria-disabled={busy}
            onClick={() => {
              if (!busy) void submit({});
            }}
          >
            Stop all tests of the company
          </button>{" "}
          <button
            type="button"
            onClick={() => {
              setAsking(false);
            }}
          >
            Cancel
          </button>
        </div>
      ) : (
        <button
          type="button"
          onClick={() => {
            setAsking(true);
          }}
        >
          Stop everything…
        </button>
      )}
    </>
  );
}
