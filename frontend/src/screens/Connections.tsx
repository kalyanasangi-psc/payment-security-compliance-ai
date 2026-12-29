import { useEffect, useState } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useAll, useLoad, usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { age } from "../ui/age";
import { Choices, Failure, Load, PagedList, ScreenTitle, SelectField, TextField } from "../ui/parts";
import { PasskeyForm } from "../ui/PasskeyForm";
import { reasonText } from "../ui/uploads";
import { encodeId } from "./ids";

type Connection = Schemas["Connection"];
type Provider = Schemas["ConnectionProviders"]["items"][number];
type Plan = Schemas["CollectionPlan"];
type Job = Schemas["CollectionJob"];
type Assessment = Schemas["AssessmentSummary"];

const POLL_MS = 3000;
const SCHEDULES = [
  { value: "manual", text: "Only when somebody asks" },
  { value: "daily", text: "Every day" },
  { value: "weekly", text: "Every week" },
];

/** Why a run failed. What the file checks refuse has its own texts. */
const FAILURES: Record<string, string> = {
  access_refused: "The system refused the credential, or the credential has too few rights.",
  not_found: "The repository or folder was not found, or the credential may not see it.",
  rate_limited: "The system asked to try again later.",
  source_unavailable: "The system could not be reached.",
  address_forbidden: "The address leads to a place that must not be read.",
  unexpected_answer: "The system gave an answer that is not understood.",
  too_large: "There is too much to read.",
  upload_failed: "The result could not be handed over.",
  internal_error: "Something went wrong on our side.",
  collector_not_running: "The program that reads connected systems is not running.",
  collector_lost: "The run was interrupted.",
  access_ended: "Whoever asked for this may no longer collect evidence. Save the plan again.",
  assessment_closed: "The assessment is closed.",
  requirement_not_assessed: "A requirement is no longer part of the assessment. Save the plan again.",
  connection_revoked: "The connection was deleted.",
  plan_ended: "This is no longer collected.",
};
const failure = (code: string) => FAILURES[code] ?? reasonText(code);

function state(c: Connection): string {
  if (c.paused) return "Paused";
  if (c.status === "verified") return "Works";
  return c.status === "failed" ? "Does not work" : "Not checked yet";
}

/** The systems one product is connected to, and what is read from them. */
export function Connections() {
  const { organizationId, productId = "" } = useParams();
  const membership = useMembership();
  const connections = useLoad<{ items: Connection[] }>(`/connections?productId=${encodeId(productId)}`);
  const providers = useLoad<Schemas["ConnectionProviders"]>("/connection-providers");
  const [adding, setAdding] = useState(false);
  return (
    <>
      <ScreenTitle>Connections</ScreenTitle>
      <p>
        The platform reads settings and scan results from a connected system and keeps them as evidence. It only reads,
        and never source code, build logs or the names of people.
      </p>
      <Load of={providers}>
        {({ items: known }) => (
          <Load of={connections}>
            {({ items }) => (
              <>
                {items.length === 0 && <p>Nothing is connected yet.</p>}
                {items.map((c) => (
                  <ConnectionPanel
                    key={c.connectionId}
                    connection={c}
                    providers={known}
                    organizationId={organizationId}
                    changed={connections.reload}
                  />
                ))}
                {may(membership, "createConnection") &&
                  (adding ? (
                    <NewConnection
                      productId={productId}
                      providers={known}
                      done={() => {
                        setAdding(false);
                        connections.reload();
                      }}
                    />
                  ) : (
                    <button
                      type="button"
                      className="primary"
                      onClick={() => {
                        setAdding(true);
                      }}
                    >
                      Connect a system
                    </button>
                  ))}
              </>
            )}
          </Load>
        )}
      </Load>
    </>
  );
}

/** Where a notice about a connection leads. */
export function OneConnection() {
  const { connectionId } = useParams();
  const connections = useLoad<{ items: Connection[] }>("/connections");
  const providers = useLoad<Schemas["ConnectionProviders"]>("/connection-providers");
  return (
    <>
      <ScreenTitle>Connection</ScreenTitle>
      <Load of={providers}>
        {({ items: known }) => (
          <Load of={connections}>
            {({ items }) => {
              const found = items.find((c) => c.connectionId === connectionId);
              if (!found) return <p>This connection was deleted, or you have no access to it.</p>;
              return <ConnectionPanel connection={found} providers={known} changed={connections.reload} />;
            }}
          </Load>
        )}
      </Load>
    </>
  );
}

function ConnectionPanel(props: {
  connection: Connection;
  providers: Provider[];
  organizationId?: string | undefined;
  changed: () => void;
}) {
  const { connection: c, changed } = props;
  const membership = useMembership();
  const path = `/connections/${encodeId(c.connectionId)}`;
  const provider = props.providers.find((p) => p.provider === c.provider);
  const plans = useLoad<Schemas["CollectionPlans"]>(`${path}/plans`);
  const jobs = usePages<Job>(`${path}/jobs?limit=5`);
  const [deleting, setDeleting] = useState(false);
  const running = jobs.items.some((j) => j.finishedAt === null);
  const reloadPlans = plans.reload;
  const reloadJobs = jobs.first.reload;
  const refresh = () => {
    changed();
    reloadPlans();
    reloadJobs();
  };
  useEffect(() => {
    if (!running) return undefined;
    const timer = setInterval(() => {
      changed();
      reloadPlans();
      reloadJobs();
    }, POLL_MS);
    return () => {
      clearInterval(timer);
    };
  }, [running, changed, reloadPlans, reloadJobs]);
  const manages = may(membership, "createConnection");
  const title = (capability: string | null) =>
    capability === null
      ? "Check of the connection"
      : (provider?.capabilities.find((x) => x.capability === capability)?.title ?? capability);

  return (
    <section className="panel" aria-label={c.name}>
      <h2>{c.name}</h2>
      <dl>
        <dt>System</dt>
        <dd>
          {provider?.title ?? c.provider}
          {c.practice && " (practice system with invented data)"}
        </dd>
        <dt>What</dt>
        <dd>
          {c.resource} at {c.baseUrl}
        </dd>
        <dt>State</dt>
        <dd>
          {state(c)}
          {c.verifiedAt !== null && c.status === "verified" && `, checked ${age(c.verifiedAt)}`}
          {c.lastError !== null && <p className="hint">{failure(c.lastError)}</p>}
          {c.paused && <p className="hint">Nothing is collected until the connection continues.</p>}
        </dd>
      </dl>
      {manages && !deleting && (
        <p>
          <Act path={`${path}/verification`} text="Check the connection" about={c.name} done={refresh} />{" "}
          <Act
            path={`${path}/pause`}
            body={{ paused: !c.paused }}
            put
            text={c.paused ? "Continue" : "Pause"}
            about={c.name}
            done={refresh}
          />{" "}
          <button
            type="button"
            aria-label={`Delete ${c.name}`}
            onClick={() => {
              setDeleting(true);
            }}
          >
            Delete
          </button>
        </p>
      )}
      {deleting && (
        <PasskeyForm
          title={`Delete ${c.name}`}
          statement="The credential is deleted at once and nothing more is collected. Evidence already collected stays."
          path={path}
          body={{}}
          terms={{
            approval: { action: "deleteConnection", resourceType: "connection", resourceId: c.connectionId },
            remove: true,
          }}
          onDone={changed}
        >
          <button
            type="button"
            onClick={() => {
              setDeleting(false);
            }}
          >
            Keep it
          </button>
        </PasskeyForm>
      )}
      <h3>What is collected</h3>
      <Load of={plans}>
        {({ items }) => (
          <Plans
            plans={items}
            connection={c}
            title={title}
            organizationId={props.organizationId}
            provider={provider}
            running={running}
            changed={refresh}
          />
        )}
      </Load>
      <h3>Last runs</h3>
      <p role="status" className="hint">
        {running ? "Running. This list refreshes itself." : ""}
      </p>
      <PagedList pages={jobs} empty="Nothing has run yet.">
        {(items) => (
          <ul className="entries">
            {items.map((j) => (
              <li key={j.jobId}>
                <p>
                  {title(j.capability)}: {outcome(j)}
                </p>
                <p className="hint">
                  {new Date(j.createdAt).toLocaleString()}, {j.scheduled ? "by schedule" : "asked for by a person"}
                </p>
              </li>
            ))}
          </ul>
        )}
      </PagedList>
    </section>
  );
}

function outcome(j: Job): string {
  if (j.status === "failed") return `Failed. ${failure(j.error ?? "")}`;
  if (j.status === "queued") return "Waiting";
  if (j.status === "claimed") return "Being read";
  if (j.status === "checking") return "The result is being checked";
  if (j.unchanged) return "Nothing has changed";
  const parts = j.notRead ?? 0;
  if (parts === 0) return "Done";
  return `Done, but ${parts === 1 ? "one part" : `${String(parts)} parts`} could not be read. That does not mean that something is missing there.`;
}

/** One button that does one thing, and says so if it fails. */
function Act(props: { path: string; body?: object; put?: boolean; remove?: boolean; text: string; about: string; done: () => void }) {
  const { submit, busy, error } = useSubmit(props.path, props.done, {
    ...(props.put && { put: true }),
    ...(props.remove && { remove: true }),
  });
  return (
    <>
      <button
        type="button"
        aria-label={`${props.text}: ${props.about}`}
        aria-disabled={busy}
        onClick={() => {
          if (!busy) void submit(props.body ?? {});
        }}
      >
        {props.text}
      </button>
      {error && <Failure error={error} />}
    </>
  );
}

function Plans(props: {
  plans: Plan[];
  connection: Connection;
  provider: Provider | undefined;
  organizationId: string | undefined;
  title: (capability: string) => string;
  running: boolean;
  changed: () => void;
}) {
  const { plans, connection, organizationId, title } = props;
  const collects = may(useMembership(), "startCollection");
  const [adding, setAdding] = useState(false);
  const path = `/connections/${encodeId(connection.connectionId)}/plans`;
  const ready = connection.status === "verified" && !connection.paused;
  return (
    <>
      {plans.length === 0 && <p>Nothing yet.</p>}
      <ul className="entries">
        {plans.map((p) => {
          const about = `${title(p.capability)} for ${p.requirementIds.join(", ")}`;
          return (
            <li key={p.planId}>
              <p>
                <strong>{title(p.capability)}</strong> for {p.requirementIds.join(", ")}
              </p>
              <p className="hint">
                {SCHEDULES.find((s) => s.value === p.schedule)?.text}
                {p.lastSuccessAt !== null && `; last read ${age(p.lastSuccessAt)}`}
                {p.nextDueAt !== null && `; next on ${new Date(p.nextDueAt).toLocaleString()}`}
              </p>
              {organizationId !== undefined && p.evidenceId !== null && (
                <p>
                  <Link
                    to={`/organizations/${encodeId(organizationId)}/assessments/${encodeId(p.assessmentId)}/evidence/${encodeId(p.evidenceId)}`}
                    aria-label={`Show the evidence: ${about}`}
                  >
                    Show the evidence
                  </Link>
                </p>
              )}
              {collects && (
                <p>
                  {ready && !props.running && (
                    <Act path={`${path}/${encodeId(p.planId)}/jobs`} text="Collect now" about={about} done={props.changed} />
                  )}{" "}
                  <Act path={`${path}/${encodeId(p.planId)}`} remove text="Stop collecting" about={about} done={props.changed} />
                </p>
              )}
            </li>
          );
        })}
      </ul>
      {collects && !ready && <p className="hint">Collecting starts once the connection was checked and is not paused.</p>}
      {collects &&
        organizationId !== undefined &&
        (adding ? (
          <NewPlan
            path={path}
            connection={connection}
            organizationId={organizationId}
            capabilities={props.provider?.capabilities ?? []}
            done={() => {
              setAdding(false);
              props.changed();
            }}
          />
        ) : (
          <button
            type="button"
            aria-label={`Choose what to collect: ${connection.name}`}
            onClick={() => {
              setAdding(true);
            }}
          >
            Choose what to collect
          </button>
        ))}
    </>
  );
}

function NewPlan(props: {
  path: string;
  connection: Connection;
  organizationId: string;
  capabilities: Provider["capabilities"];
  done: () => void;
}) {
  const assessments = useAll<Assessment>(`/assessments?organizationId=${encodeId(props.organizationId)}`);
  const environments = useLoad<Schemas["Environment"][]>(
    `/products/${encodeId(props.connection.productId)}/environments`,
  );
  const [assessment, setAssessment] = useState("");
  const [capability, setCapability] = useState("");
  const [schedule, setSchedule] = useState("manual");
  const [requirements, setRequirements] = useState<string[]>([]);
  const { submit, busy, error } = useSubmit(props.path, props.done, { put: true });
  return (
    <form
      className="panel"
      aria-label="Choose what to collect"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy || requirements.length === 0) return;
        void submit({ assessmentId: assessment, capability, requirementIds: requirements, schedule });
      }}
    >
      <SelectField
        label="What to read"
        value={capability}
        options={props.capabilities.map((c) => ({ value: c.capability, text: `${c.title}: ${c.description}` }))}
        onChange={setCapability}
      />
      <Load of={environments}>
        {(places) => (
          <Load of={assessments}>
            {(all) => (
              <SelectField
                label="Assessment"
                value={assessment}
                options={all
                  .filter((a) => !a.immutable && places.some((e) => e.environmentId === a.environmentId))
                  .map((a) => ({ value: a.assessmentId, text: a.name }))}
                onChange={(id) => {
                  setAssessment(id);
                  setRequirements([]);
                }}
              />
            )}
          </Load>
        )}
      </Load>
      {assessment !== "" && (
        <RequirementChoice assessmentId={assessment} chosen={requirements} onChange={setRequirements} />
      )}
      <SelectField label="How often" value={schedule} options={SCHEDULES} onChange={setSchedule} />
      <p className="hint">
        Whoever plans or starts a collection takes part in the evidence, so somebody else has to judge it.
      </p>
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy || requirements.length === 0}>
        Save
      </button>
    </form>
  );
}

function RequirementChoice(props: { assessmentId: string; chosen: string[]; onChange: (ids: string[]) => void }) {
  const requirements = useAll<Schemas["requirementStatus"]>(`/assessments/${encodeId(props.assessmentId)}/requirements`);
  return (
    <Load of={requirements}>
      {(items) => (
        <Choices
          legend="Requirements it is evidence for"
          options={items.map((r) => ({ value: r.requirementId, text: `${r.requirementId} ${r.title ?? ""}`.trim() }))}
          chosen={props.chosen}
          onChange={props.onChange}
        />
      )}
    </Load>
  );
}

function NewConnection(props: { productId: string; providers: Provider[]; done: () => void }) {
  const environments = useLoad<Schemas["Environment"][]>(`/products/${encodeId(props.productId)}/environments`);
  const [environment, setEnvironment] = useState("");
  const [kind, setKind] = useState("");
  const [practice, setPractice] = useState(false);
  const [name, setName] = useState("");
  const [address, setAddress] = useState("");
  const [resource, setResource] = useState("");
  const [credential, setCredential] = useState("");
  const provider = props.providers.find((p) => p.provider === kind);
  const github = kind === "github";
  const baseUrl = practice ? (provider?.practiceAddress ?? "") : (provider?.address ?? address.trim());
  const filled = [environment, kind, name.trim(), baseUrl, resource.trim()].every((v) => v !== "");
  return (
    <PasskeyForm
      title="Connect a system"
      statement="The platform may read from this system with this credential."
      path="/connections"
      body={{
        environmentId: environment,
        name: name.trim(),
        provider: kind,
        baseUrl,
        resource: resource.trim(),
        credential: credential.trim(),
      }}
      terms={{
        approval: { action: "createConnection", resourceType: "connection", resourceId: "new" },
        unsigned: "credential",
      }}
      ready={filled && credential.trim().length >= 8}
      onDone={props.done}
    >
      <Load of={environments}>
        {(items) => (
          <SelectField
            label="Environment"
            value={environment}
            options={items.map((e) => ({ value: e.environmentId, text: e.name }))}
            onChange={setEnvironment}
          />
        )}
      </Load>
      <SelectField
        label="System"
        value={kind}
        options={props.providers.map((p) => ({ value: p.provider, text: p.title }))}
        onChange={(value) => {
          setKind(value);
          setPractice(false);
        }}
      />
      {provider && typeof provider.practiceAddress === "string" && (
        <label className="choice">
          <input
            type="checkbox"
            checked={practice}
            onChange={(e) => {
              setPractice(e.target.checked);
            }}
          />
          Use the practice system with invented data
        </label>
      )}
      <TextField label="Name for this connection" maxLength={100} value={name} onChange={setName} />
      {provider?.address === null && !practice && (
        <TextField
          label="Address"
          type="url"
          maxLength={300}
          value={address}
          onChange={setAddress}
          hint="Starts with https:// and can be reached from the internet."
        />
      )}
      {provider && (
        <>
          <TextField
            label={github ? "Repository" : "Folder or job"}
            value={resource}
            onChange={setResource}
            hint={github ? "As owner/name." : "As named in Jenkins, parts separated by /."}
          />
          <TextField
            label={github ? "Access token" : "User name and API token"}
            type="password"
            maxLength={8192}
            value={credential}
            onChange={setCredential}
            hint={
              github
                ? "A token for this one repository with read rights only. It is stored encrypted and never shown again."
                : "As user:token, for a user with read rights only. It is stored encrypted and never shown again."
            }
          />
        </>
      )}
    </PasskeyForm>
  );
}
