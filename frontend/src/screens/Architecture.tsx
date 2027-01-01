import { useEffect, useRef, useState, type ReactNode } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad, useSubmit } from "../api/hooks";
import { Diagram } from "../architecture/Diagram";
import {
  CONNECTIONS, DATA_TYPES, ELEMENT_TYPES, EMPTY, flowsWith, idsOf, nameOf, nextId, RELATIONSHIP_TYPES, without,
  type Boundary, type Element, type Flow, type Model, type Relationship,
} from "../architecture/model";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Choices, Failure, Load, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";

type Version = Schemas["ArchitectureVersionSummary"];
type Stored = Schemas["customer-architecture.schema"];
const options = (codes: readonly string[]) => codes.map((value) => ({ value, text: label(value) }));

/** Without who said what, which is not for the browser to send. */
function modelOf(stored: Stored): Model {
  return {
    elements: stored.elements.map(({ elementId, type, name, componentVersion }) => ({
      elementId, type, name, ...(componentVersion !== undefined && { componentVersion }),
    })),
    relationships: stored.relationships.map(({ relationshipId, from, to, type }) => ({ relationshipId, from, to, type })),
    dataFlows: stored.dataFlows.map(({ flowId, kind, dataTypes, path }) => ({ flowId, kind, dataTypes, path })),
    trustBoundaries: stored.trustBoundaries.map(({ boundaryId, name, members }) => ({ boundaryId, name, members })),
  };
}

const stateOf = (v: Version) =>
  v.decision ? label(v.decision.decision === "confirm" ? "confirmed" : "rejected") : "Not confirmed yet";

interface Read {
  text: string;
  facts: { label: string; sources: { kind: string; ref: string }[] }[] | undefined;
}

/** What the AI read in the chat or in evidence, by name. */
function proposedParts(s: Stored): Read[] {
  const name = (id: string) => s.elements.find((e) => e.elementId === id)?.name ?? id;
  const inferred = (p: { facts?: { label: string }[] }) => p.facts?.some((f) => f.label === "ai_inference");
  return [
    ...s.elements.filter(inferred).map((e) => ({ text: `${e.name} (${label(e.type)}${e.componentVersion ? `, version ${e.componentVersion}` : ""})`, facts: e.facts })),
    ...s.relationships.filter(inferred).map((r) => ({ text: `${name(r.from)} ${CONNECTIONS[r.type]} ${name(r.to)}`, facts: r.facts })),
    ...s.dataFlows.filter(inferred).map((f) => ({ text: `${f.path.map(name).join(" → ")}: ${f.dataTypes.map(label).join(", ")}`, facts: f.facts })),
    ...s.trustBoundaries.filter(inferred).map((b) => ({ text: `${b.name}: ${b.members.map(name).join(", ")}`, facts: b.facts })),
  ];
}

/** Where the AI read a part. Only for what this version proposed: an earlier run may be of another assessment. */
function Where({ of, version }: { of: Read; version: Version }) {
  const organization = encodeId(useParams().organizationId);
  const sources = of.facts?.flatMap((f) => f.sources) ?? [];
  const source = sources.find((s) => s.kind === "chat_message" || s.kind === "evidence_record");
  if (!source || !version.proposal || !sources.some((s) => s.ref === version.proposal?.agentRunId)) return null;
  const assessment = `/organizations/${organization}/assessments/${encodeId(version.proposal.assessmentId)}`;
  return source.kind === "chat_message" ? (
    <Link to={`${assessment}/facts`} aria-label={`The chat where the AI read ${of.text}`}>
      read in the chat
    </Link>
  ) : (
    <Link to={`${assessment}/evidence/${encodeId(source.ref)}`} aria-label={`The evidence where the AI read ${of.text}`}>
      read in this evidence
    </Link>
  );
}

/** The systems of an environment: every version, as diagrams and as lists that can be changed. */
export function Architecture() {
  const params = useParams();
  const path = `/environments/${encodeId(params.environmentId)}/architecture-versions`;
  const versions = useLoad<Version[]>(path);
  const [chosen, setChosen] = useState<string>();
  const [saved, setSaved] = useState("");
  const done = (text: string) => {
    setSaved(text);
    setChosen(undefined);
    versions.reload();
  };
  return (
    <>
      <ScreenTitle>Architecture</ScreenTitle>
      <p>
        The systems of this environment, how they are connected and which data flows through them. A saved version never
        changes; every change makes a new one.{" "}
        <Link to={`/organizations/${encodeId(params.organizationId)}/products`}>Back to products and environments</Link>
      </p>
      <p role="status">{saved}</p>
      <Load of={versions}>
        {(all) => {
          const newest = all[0];
          const shown = all.find((v) => v.architectureVersionId === chosen) ?? newest;
          if (!shown || !newest) return <Editor key="first" path={path} basedOn={null} start={EMPTY} done={done} />;
          return (
            <>
              {all.length > 1 && (
                <SelectField
                  label="Version"
                  value={shown.architectureVersionId}
                  options={all.map((v) => ({
                    value: v.architectureVersionId,
                    text: `${String(v.versionNo)} of ${new Date(v.createdAt).toLocaleDateString()}: ${stateOf(v)}`,
                  }))}
                  onChange={(id) => {
                    setChosen(id || undefined);
                  }}
                />
              )}
              <One
                key={shown.architectureVersionId}
                version={shown}
                before={all.find(
                  (v) => v.versionNo < shown.versionNo && !(v.proposedByAi && v.decision?.decision === "reject"),
                )}
                standing={all.find((v) => !(v.proposedByAi && v.decision?.decision === "reject"))}
                newest={shown === newest}
                path={path}
                done={done}
              />
            </>
          );
        }}
      </Load>
    </>
  );
}

interface OneProps {
  version: Version;
  before: Version | undefined;
  /** The newest version that is not a rejected proposal of the AI: changes start from it. */
  standing: Version | undefined;
  newest: boolean;
  path: string;
  done: (text: string) => void;
}

function One({ version: v, before, standing, newest, path, done }: OneProps) {
  const refused = newest && v.proposedByAi && v.decision?.decision === "reject";
  const shown = refused ? standing : v;
  const stored = useLoad<Stored>(`/architecture-versions/${(shown ?? v).architectureVersionId}`);
  const [draft, setDraft] = useState(false);
  return (
    <>
      <h2>
        Version {v.versionNo}: {stateOf(v)}
      </h2>
      {v.decision?.corrections && <p className="written">To correct: {v.decision.corrections}</p>}
      {!newest && <p className="hint">This is an earlier version. Only the newest one can be changed.</p>}
      {v.proposedByAi && !v.decision && (
        <p>The AI added to this version what it read in the chat or in evidence. It counts for nothing until you confirm it.</p>
      )}
      {refused && (
        <p>
          You rejected what the AI proposed here; it will not propose it again.{" "}
          {shown ? `Below is version ${String(shown.versionNo)}, as it was before.` : "Describe your systems yourself:"}
        </p>
      )}
      {before && <Difference version={v} before={before} />}
      {!shown && <Editor path={path} basedOn={v.architectureVersionId} start={EMPTY} versionNo={v.versionNo} done={done} />}
      {shown && (
        <Load of={stored}>
          {(s) => {
            const proposed = proposedParts(s);
            return (
              <>
                {newest && !v.decision && <Decide version={v} draft={draft} done={done} />}
                {proposed.length > 0 && (
                  <details open={!v.decision}>
                    <summary>Read by the AI ({proposed.length})</summary>
                    {!v.decision && (
                      <p>
                        The names stand where the AI read them. The kind of each connection and of the data is its own
                        reading: compare it before you confirm.
                      </p>
                    )}
                    <ul>
                      {proposed.map((part, i) => (
                        <li key={i}>
                          {part.text} <Where of={part} version={shown} />
                        </li>
                      ))}
                    </ul>
                  </details>
                )}
                <Editor
                  path={path}
                  basedOn={newest ? v.architectureVersionId : undefined}
                  start={modelOf(s)}
                  versionNo={v.versionNo}
                  onDraft={setDraft}
                  done={done}
                />
              </>
            );
          }}
        </Load>
      )}
    </>
  );
}

/** The decision is about the stored version, so there is none while the screen shows something else. */
function Decide({ version, draft, done }: { version: Version; draft: boolean; done: (text: string) => void }) {
  const [wrong, setWrong] = useState(false);
  const [corrections, setCorrections] = useState("");
  const { submit, busy, error } = useSubmit(`/architecture-versions/${version.architectureVersionId}/confirmation`, () => {
    done(wrong ? (version.proposedByAi ? "Rejected." : "Rejected. Save a corrected version next.") : `Version ${String(version.versionNo)} is confirmed.`);
  }, { etag: version.etag });
  if (!may(useMembership(), "confirmProfile")) {
    return <p className="hint">A compliance manager or product owner confirms this version.</p>;
  }
  if (draft) {
    return <p className="hint">You are changing this version. Save or undo your changes before it is confirmed or rejected.</p>;
  }
  return (
    <form
      className="panel"
      aria-labelledby="confirm"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit(wrong ? { decision: "reject", corrections: corrections.trim() } : { decision: "confirm" });
      }}
    >
      <h2 id="confirm">Is this how your systems are?</h2>
      <p>Assessments rest on confirmed versions only. This can be decided once.</p>
      {wrong && <TextArea label="What is wrong" value={corrections} onChange={setCorrections} />}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        {wrong ? "Reject this version" : "Confirm this version"}
      </button>{" "}
      <button
        type="button"
        onClick={() => {
          setWrong(!wrong);
        }}
      >
        {wrong ? "Back" : "Something is wrong"}
      </button>
    </form>
  );
}

function Difference({ version, before }: { version: Version; before: Version }) {
  const [open, setOpen] = useState(false);
  return (
    <details
      onToggle={(e) => {
        setOpen(e.currentTarget.open);
      }}
    >
      <summary>What changed since version {before.versionNo}</summary>
      {open && <Changes of={version.architectureVersionId} against={before.architectureVersionId} />}
    </details>
  );
}

function Changes({ of, against }: { of: string; against: string }) {
  const diff = useLoad<Schemas["ArchitectureDiff"]>(`/architecture-versions/${of}/diff?against=${against}`);
  return (
    <Load of={diff}>
      {(d) => (
        <>
          <p>Components concerned: {d.affectedComponents.join(", ") || "none"}</p>
          <ul>
            {d.changes.map((c) => (
              <li key={`${c.part} ${c.id}`}>
                {label(c.part)} {String((c.after ?? c.before)?.["name"] ?? c.id)}: {label(c.change)}
              </li>
            ))}
          </ul>
        </>
      )}
    </Load>
  );
}

type Part =
  | { kind: "element"; part?: Element }
  | { kind: "relationship"; part?: Relationship }
  | { kind: "flow"; part?: Flow }
  | { kind: "boundary"; part?: Boundary };

interface EditorProps {
  path: string;
  /** Null for the first version, undefined where nothing can be changed. */
  basedOn: string | null | undefined;
  start: Model;
  versionNo?: number;
  /** Told whether the screen shows something that is not stored. */
  onDraft?: (draft: boolean) => void;
  done: (text: string) => void;
}

/** Puts a part in the place of the one with the same id, or at the end. */
function put<T>(all: T[], part: T, id: (of: T) => string): T[] {
  return all.some((p) => id(p) === id(part)) ? all.map((p) => (id(p) === id(part) ? part : p)) : [...all, part];
}

function Editor({ path, basedOn, start: stored, versionNo = 0, onDraft, done }: EditorProps) {
  const edits = may(useMembership(), "createArchitectureVersion") && basedOn !== undefined;
  const [start] = useState(stored);
  const [model, setModel] = useState(start);
  // Also those taken out since: another part with the same id would pass for the old one.
  const [ids, setIds] = useState(() => idsOf(start));
  const [editing, setEditing] = useState<Part>();
  const [said, setSaid] = useState("");
  const panel = useRef<HTMLDivElement>(null);
  const { submit, busy, error } = useSubmit(path, () => {
    done("Saved as a new version. A person confirms it next.");
  });
  const changed = model !== start;
  useEffect(() => {
    if (!changed) return;
    const warn = (e: BeforeUnloadEvent) => {
      e.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => {
      window.removeEventListener("beforeunload", warn);
    };
  }, [changed]);
  const draft = changed || editing !== undefined;
  useEffect(() => {
    onDraft?.(draft);
  }, [onDraft, draft]);
  useEffect(() => {
    if (editing) panel.current?.querySelector<HTMLElement>("input, select")?.focus();
  }, [editing]);
  const name = (id: string) => nameOf(model, id);
  const change = (next: Model, text: string) => {
    setModel(next);
    setIds([...new Set([...ids, ...idsOf(next)])]);
    setEditing(undefined);
    setSaid(`${text} Not saved yet.`);
  };
  const close = () => {
    setEditing(undefined);
  };
  const removeElement = (e: Element) => {
    const flows = flowsWith(model, e.elementId);
    if (flows.length > 0) {
      setSaid(`“${e.name}” is part of ${String(flows.length)} data flow(s). Change or remove those first.`);
      return;
    }
    const gone = model.relationships.filter((r) => r.from === e.elementId || r.to === e.elementId).length;
    change(without(model, e.elementId), `Removed “${e.name}”${gone > 0 ? ` and ${String(gone)} connection(s)` : ""}.`);
  };
  const choose = (id: string) => {
    const part = model.elements.find((e) => e.elementId === id);
    if (part) setEditing({ kind: "element", part });
  };
  const buttons = (what: string, edit: () => void, remove: () => void) =>
    edits && (
      <>
        {" "}
        <button type="button" aria-label={`Change ${what}`} onClick={edit}>
          Change
        </button>{" "}
        <button type="button" aria-label={`Remove ${what}`} onClick={remove}>
          Remove
        </button>
      </>
    );
  const enough = model.elements.length > 1;
  return (
    <>
      {model.elements.length > 0 && (
        <>
          {edits && <p className="hint">Choose a component in the diagram to change it, or use the lists below.</p>}
          <Diagram model={model} file={`architecture-${changed ? "draft" : `v${String(versionNo)}`}`} onChoose={edits ? choose : undefined} />
        </>
      )}
      {edits && (
        <div className="panel">
          <p role="status">{said}</p>
          {error && <Failure error={error} />}
          <button
            type="button"
            className="primary"
            aria-disabled={busy || !changed || model.elements.length === 0}
            onClick={() => {
              if (!busy && changed && model.elements.length > 0) void submit({ basedOn, ...model });
            }}
          >
            Save as a new version
          </button>{" "}
          {changed && (
            <button
              type="button"
              onClick={() => {
                setModel(start);
                setEditing(undefined);
                setSaid("Your changes are undone.");
              }}
            >
              Undo my changes
            </button>
          )}
        </div>
      )}
      <div ref={panel}>
        {editing?.kind === "element" && (
          <ElementForm
            key={editing.part?.elementId ?? "new"}
            model={model}
            ids={ids}
            part={editing.part}
            cancel={close}
            save={(part) => {
              change({ ...model, elements: put(model.elements, part, (p) => p.elementId) }, `“${part.name}” is in the model.`);
            }}
          />
        )}
        {editing?.kind === "relationship" && (
          <ConnectionForm
            key={editing.part?.relationshipId ?? "new"}
            model={model}
            ids={ids}
            part={editing.part}
            cancel={close}
            save={(part) => {
              change({ ...model, relationships: put(model.relationships, part, (p) => p.relationshipId) }, "The connection is in the model.");
            }}
          />
        )}
        {editing?.kind === "flow" && (
          <FlowForm
            key={editing.part?.flowId ?? "new"}
            model={model}
            ids={ids}
            part={editing.part}
            cancel={close}
            save={(part) => {
              change({ ...model, dataFlows: put(model.dataFlows, part, (p) => p.flowId) }, "The data flow is in the model.");
            }}
          />
        )}
        {editing?.kind === "boundary" && (
          <BoundaryForm
            key={editing.part?.boundaryId ?? "new"}
            model={model}
            ids={ids}
            part={editing.part}
            cancel={close}
            save={(part) => {
              change({ ...model, trustBoundaries: put(model.trustBoundaries, part, (p) => p.boundaryId) }, `“${part.name}” is in the model.`);
            }}
          />
        )}
      </div>
      <Section title="Components" none="No component yet." add={edits ? "Add a component" : undefined} onAdd={() => { setEditing({ kind: "element" }); }}>
        {model.elements.map((e) => (
          <li key={e.elementId}>
            {e.name}{" "}
            <span className="hint">
              ({label(e.type)}
              {e.componentVersion && ` ${e.componentVersion}`})
            </span>
            {buttons(e.name, () => { setEditing({ kind: "element", part: e }); }, () => { removeElement(e); })}
          </li>
        ))}
      </Section>
      <Section title="Connections" none="No connection yet." add={edits && enough ? "Add a connection" : undefined} onAdd={() => { setEditing({ kind: "relationship" }); }}>
        {model.relationships.map((r) => {
          const text = `${name(r.from)} → ${name(r.to)}: ${CONNECTIONS[r.type]}`;
          return (
            <li key={r.relationshipId}>
              {text}
              {buttons(text, () => { setEditing({ kind: "relationship", part: r }); }, () => {
                change({ ...model, relationships: model.relationships.filter((x) => x !== r) }, "Removed the connection.");
              })}
            </li>
          );
        })}
      </Section>
      <Section title="Data flows" none="No data flow yet." add={edits && enough ? "Add a data flow" : undefined} onAdd={() => { setEditing({ kind: "flow" }); }}>
        {model.dataFlows.map((f) => {
          const text = `${f.path.map(name).join(" → ")}: ${f.dataTypes.map(label).join(", ")}`;
          return (
            <li key={f.flowId}>
              {text} <span className="hint">({label(f.kind)})</span>
              {buttons(text, () => { setEditing({ kind: "flow", part: f }); }, () => {
                change({ ...model, dataFlows: model.dataFlows.filter((x) => x !== f) }, "Removed the data flow.");
              })}
            </li>
          );
        })}
      </Section>
      <Section title="Trust boundaries" none="No trust boundary yet." add={edits && enough ? "Add a trust boundary" : undefined} onAdd={() => { setEditing({ kind: "boundary" }); }}>
        {model.trustBoundaries.map((b) => (
          <li key={b.boundaryId}>
            {b.name}: {b.members.map(name).join(", ") || "nothing inside"}
            {buttons(b.name, () => { setEditing({ kind: "boundary", part: b }); }, () => {
              change({ ...model, trustBoundaries: model.trustBoundaries.filter((x) => x !== b) }, `Removed “${b.name}”.`);
            })}
          </li>
        ))}
      </Section>
    </>
  );
}

function Section(props: { title: string; none: string; add: string | undefined; onAdd: () => void; children: ReactNode[] }) {
  return (
    <section aria-label={props.title}>
      <h2>{props.title}</h2>
      {props.children.length === 0 ? <p>{props.none}</p> : <ul>{props.children}</ul>}
      {props.add && (
        <button type="button" onClick={props.onAdd}>
          {props.add}
        </button>
      )}
    </section>
  );
}

interface FormProps<T> {
  model: Model;
  /** Every id in use, or in use before. */
  ids: string[];
  part: T | undefined;
  cancel: () => void;
  save: (part: T) => void;
}

function PartForm(props: { title: string; ready?: boolean; cancel: () => void; save: () => void; children: ReactNode }) {
  const { ready = true } = props;
  return (
    <form
      className="panel"
      aria-label={props.title}
      onSubmit={(e) => {
        e.preventDefault();
        if (ready) props.save();
      }}
    >
      <h2>{props.title}</h2>
      {props.children}
      <button type="submit" aria-disabled={!ready}>
        Take over
      </button>{" "}
      <button type="button" onClick={props.cancel}>
        Cancel
      </button>
    </form>
  );
}

const components = (model: Model) => model.elements.map((e) => ({ value: e.elementId, text: e.name }));

function ElementForm({ model, ids, part, cancel, save }: FormProps<Element>) {
  const [name, setName] = useState(part?.name ?? "");
  const [type, setType] = useState<string>(part?.type ?? "");
  const [version, setVersion] = useState(part?.componentVersion ?? "");
  const taken = model.elements.some((e) => e.elementId !== part?.elementId && e.name.toLowerCase() === name.trim().toLowerCase());
  return (
    <PartForm
      title={part ? `Change ${part.name}` : "New component"}
      ready={!taken}
      cancel={cancel}
      save={() => {
        save({
          elementId: part?.elementId ?? nextId("c", ids),
          type: type as Element["type"],
          name: name.trim(),
          ...(version.trim() && { componentVersion: version.trim() }),
        });
      }}
    >
      <TextField label="Name" value={name} maxLength={128} onChange={setName} hint="Letters, digits, spaces and . _ : -" />
      {taken && <p role="alert">Another component has this name.</p>}
      <SelectField label="Kind of component" value={type} options={options(ELEMENT_TYPES)} onChange={setType} />
      <TextField label="Its version, if known" value={version} maxLength={64} optional onChange={setVersion} />
    </PartForm>
  );
}

function ConnectionForm({ model, ids, part, cancel, save }: FormProps<Relationship>) {
  const [from, setFrom] = useState(part?.from ?? "");
  const [to, setTo] = useState(part?.to ?? "");
  const [type, setType] = useState<string>(part?.type ?? "");
  return (
    <PartForm
      title={part ? "Change the connection" : "New connection"}
      ready={from !== to}
      cancel={cancel}
      save={() => {
        save({
          relationshipId: part?.relationshipId ?? nextId("r", ids),
          from, to, type: type as Relationship["type"],
        });
      }}
    >
      <SelectField label="From" value={from} options={components(model)} onChange={setFrom} />
      <SelectField label="What it does" value={type} options={RELATIONSHIP_TYPES.map((value) => ({ value, text: CONNECTIONS[value] }))} onChange={setType} />
      <SelectField label="To" value={to} options={components(model).filter((c) => c.value !== from)} onChange={setTo} />
    </PartForm>
  );
}

function FlowForm({ model, ids, part, cancel, save }: FormProps<Flow>) {
  const [kind, setKind] = useState<string>(part?.kind ?? "");
  const [data, setData] = useState<string[]>(part?.dataTypes ?? []);
  const [path, setPath] = useState<string[]>(part?.path ?? ["", ""]);
  return (
    <PartForm
      title={part ? "Change the data flow" : "New data flow"}
      ready={data.length > 0}
      cancel={cancel}
      save={() => {
        save({
          flowId: part?.flowId ?? nextId("f", ids),
          kind: kind as Flow["kind"], dataTypes: data as Flow["dataTypes"], path,
        });
      }}
    >
      <SelectField label="Kind of flow" value={kind} options={options(["payment", "sensitive"])} onChange={setKind} />
      <Choices legend="Kinds of data (never the data itself)" options={options(DATA_TYPES)} chosen={data} onChange={setData} />
      {path.map((id, i) => (
        <SelectField
          key={String(i)}
          label={i === 0 ? "Starts at" : `Then to (${String(i)})`}
          value={id}
          options={components(model)}
          onChange={(next) => {
            setPath(path.map((p, k) => (k === i ? next : p)));
          }}
        />
      ))}
      <p>
        <button
          type="button"
          onClick={() => {
            setPath([...path, ""]);
          }}
        >
          One more step
        </button>{" "}
        {path.length > 2 && (
          <button
            type="button"
            onClick={() => {
              setPath(path.slice(0, -1));
            }}
          >
            Without the last step
          </button>
        )}
      </p>
    </PartForm>
  );
}

function BoundaryForm({ model, ids, part, cancel, save }: FormProps<Boundary>) {
  const [name, setName] = useState(part?.name ?? "");
  const [members, setMembers] = useState<string[]>(part?.members ?? []);
  return (
    <PartForm
      title={part ? `Change ${part.name}` : "New trust boundary"}
      cancel={cancel}
      save={() => {
        save({
          boundaryId: part?.boundaryId ?? nextId("b", ids),
          name: name.trim(), members,
        });
      }}
    >
      <TextField label="Name" value={name} maxLength={128} onChange={setName} />
      <Choices legend="Inside it" options={components(model)} chosen={members} onChange={setMembers} />
    </PartForm>
  );
}
