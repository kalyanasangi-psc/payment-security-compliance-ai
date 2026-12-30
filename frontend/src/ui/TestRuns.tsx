import { useEffect, useRef } from "react";
import { Link } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { encodeId } from "../screens/ids";
import { Failure, Load } from "./parts";

type Job = Schemas["TestJob"];
type Test = Schemas["RequiredTest"];

const POLL_MS = 5_000;
const LIVE: Job["status"][] = ["queued", "running", "checking"];

const STATES: Record<Job["status"], string> = {
  queued: "Waiting to start",
  running: "Running",
  checking: "Over; its result is being checked",
  completed: "Done",
  failed: "Failed; there is no result",
  cancelled: "Stopped; there is no result",
  blocked: "Could not be done; there is no result",
};

const WHY: Record<string, string> = {
  permission_ended: "The permission ended.",
  cancelled: "Somebody stopped it.",
  not_permitted: "The plan was not permitted any more.",
  outside_window: "The time window of the plan was over.",
  not_needed: "The assessment did not need the test any more.",
  blocked: "The test was marked as one that cannot be done.",
  proof_missing: "Control over the website was not proven any more.",
  access_ended: "Whoever started it may not do that any more.",
  assessment_closed: "The assessment version was closed.",
  off: "Security testing is switched off.",
  service_not_running: "The testing service does not run.",
  service_lost: "The testing service was interrupted.",
  not_received_in_time: "The result did not arrive in time.",
  isolation_failed: "The test could not be shut off from everything else, so it did not start.",
  isolation_mismatch: "The test was not shut off as it has to be, so it did not start.",
  image_missing: "The program for this test is not on this machine.",
  target_unavailable: "The website did not answer.",
  job_invalid: "The testing service refused the job.",
  tool_failed: "The program for this test failed.",
  time_over: "It took longer than the plan allows.",
  limit_reached: "It needed more requests than the plan allows.",
  not_complete: "It did not look at everything.",
  stopped: "It was stopped.",
};

const when = (time: string) => new Date(time).toLocaleString();

/** Starts one test of a permitted plan. Core checks everything again. */
export function StartTest({ planId, testId, text, started }: {
  planId: string;
  testId: string;
  text: string;
  started: () => void;
}) {
  const allowed = may(useMembership(), "startSecurityTest");
  const { submit, busy, error } = useSubmit(`/test-plans/${encodeId(planId)}/jobs`, started);
  if (!allowed) return null;
  return (
    <>
      <button
        type="button"
        aria-label={`${text}: ${testId}`}
        aria-disabled={busy}
        onClick={() => {
          if (!busy) void submit({ testId });
        }}
      >
        {text}
      </button>
      {error && <Failure error={error} />}
    </>
  );
}

/** What was run from a plan. While something runs, it looks again every few seconds. */
export function TestRuns({ plan, tests, settled }: { plan: Schemas["TestPlan"]; tests: Test[]; settled: () => void }) {
  const jobs = useLoad<Job[]>(`/test-plans/${encodeId(plan.testPlanId)}/jobs`);
  const live = jobs.status === "ready" ? jobs.data.filter((j) => LIVE.includes(j.status)).length : undefined;
  const { reload } = jobs;
  useEffect(() => {
    if (!live) return undefined;
    const timer = setInterval(reload, POLL_MS);
    return () => {
      clearInterval(timer);
    };
  }, [live, reload]);
  // What the tests need changes when one starts or is over.
  const before = useRef(live);
  useEffect(() => {
    if (live === undefined || live === before.current) return;
    const first = before.current === undefined;
    before.current = live;
    if (!first) settled();
  }, [live, settled]);
  const permitted = plan.authorization?.state === "approved";
  return (
    <>
      <h3>Runs</h3>
      <Load of={jobs}>
        {(all) => (
          <>
            {permitted &&
              live === 0 &&
              plan.tests.map((t) => (
                <p key={t.testId}>
                  <StartTest
                    planId={plan.testPlanId}
                    testId={t.testId}
                    text={all.some((j) => j.testId === t.testId) ? "Run again" : "Run"}
                    started={reload}
                  />
                </p>
              ))}
            <p role="status">{live ? "A test is running. This page follows it." : ""}</p>
            {all.length === 0 && <p>No test of this plan has run yet.</p>}
            <ul className="entries">
              {all.map((j) => (
                <li key={j.jobId}>
                  <Run job={j} test={tests.find((t) => t.testId === j.testId)} changed={reload} />
                </li>
              ))}
            </ul>
          </>
        )}
      </Load>
    </>
  );
}

function Run({ job, test, changed }: { job: Job; test: Test | undefined; changed: () => void }) {
  const { submit, busy, error } = useSubmit(`/test-jobs/${encodeId(job.jobId)}/cancel`, changed);
  const requirement = test?.requirementIds[0];
  return (
    <>
      <p>
        <strong>{job.testId}</strong>: {STATES[job.status]}
      </p>
      {job.error !== null && <p>{WHY[job.error] ?? `Something went wrong (${job.error}).`}</p>}
      {job.status === "completed" && (
        <p>
          That the test was done does not say what it found.{" "}
          {job.evidenceId !== null && requirement !== undefined && (
            <Link to={`../requirements/${encodeId(requirement)}/evidence/${encodeId(job.evidenceId)}`}>
              See the result of {job.testId}
            </Link>
          )}
        </p>
      )}
      <p className="hint">
        {job.target}, asked for on {when(job.createdAt)}
        {job.endedAt !== null && `, over on ${when(job.endedAt)}`}
        {job.requests !== null && `, ${String(job.requests)} requests`}
        {job.toolVersion !== null && `, version ${job.toolVersion}`}
      </p>
      {job.mayCancel && (
        <button
          type="button"
          aria-label={`Stop this test: ${job.testId}`}
          aria-disabled={busy}
          onClick={() => {
            if (!busy) void submit({});
          }}
        >
          Stop this test
        </button>
      )}
      {error && <Failure error={error} />}
    </>
  );
}
