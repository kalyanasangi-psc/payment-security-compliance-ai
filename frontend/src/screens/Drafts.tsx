import { useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { get, type ApiError, type Schemas } from "../api/client";
import { asApiError, useLoad, usePages, useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { label } from "../ui/labels";
import { Failure, Load, PagedList, ScreenTitle, SelectField, TextArea, TextField } from "../ui/parts";
import { encodeId } from "./ids";

type Summary = Schemas["DraftSummary"];
type Full = Schemas["Draft"];

const KINDS = (["policy", "procedure", "diagram", "control_description", "questionnaire"] as const).map((value) => ({
  value,
  text: label(value),
}));

const NO_EVIDENCE =
  "A draft is no evidence and counts for nothing. Its file is refused as an upload. Evidence is the document your company has approved and really uses.";

export function Drafts() {
  const id = encodeId(useParams().assessmentId);
  const pages = usePages<Summary>(`/assessments/${id}/drafts`);
  return (
    <>
      <ScreenTitle>Drafts</ScreenTitle>
      <p className="warning">{NO_EVIDENCE}</p>
      {may(useMembership(), "createDraft") && (
        <p>
          <Link className="button primary" to="new">
            Write a draft
          </Link>
        </p>
      )}
      <PagedList pages={pages} empty="There are no drafts yet.">
        {(items) => (
          <ul className="entries" aria-label="Drafts, newest first">
            {items.map((d) => (
              <li key={d.draftId}>
                <p>
                  <Link to={encodeId(d.draftId)}>{d.title}</Link> <strong>{d.label}</strong>
                </p>
                <p className="hint">
                  {label(d.kind)}
                  {d.replacedBy !== null && ", replaced by a newer one"}. {author(d)}
                </p>
              </li>
            ))}
          </ul>
        )}
      </PagedList>
    </>
  );
}

const author = (d: Summary | Full) =>
  `${d.mine ? "You" : (d.createdBy ?? "Somebody who is no longer known")}, ${new Date(d.createdAt).toLocaleString()}`;

export function Draft() {
  const params = useParams();
  const id = encodeId(params.draftId);
  const draft = useLoad<Full>(`/drafts/${id}`);
  const writes = may(useMembership(), "createDraft");
  return (
    <>
      {draft.status === "failed" && <ScreenTitle>Draft</ScreenTitle>}
      <Load of={draft}>
        {(d) => (
          <>
            <ScreenTitle>{d.title}</ScreenTitle>
            <p className="warning">
              <strong>{d.label}.</strong> {NO_EVIDENCE}
            </p>
            <p className="hint">
              {label(d.kind)}. {author(d)}
            </p>
            {d.requirementIds.length > 0 && <p>About: {d.requirementIds.join(", ")}</p>}
            {d.replacedBy !== null && (
              <p>
                <Link to={`../drafts/${encodeId(d.replacedBy)}`}>A newer draft</Link> took its place.
              </p>
            )}
            <ul className="downloads">
              <li>
                <a href={`/api/v1/drafts/${id}/file`} download>
                  Download as text
                </a>
              </li>
            </ul>
            {/* Untrusted text: shown as it was written, never as HTML. */}
            <pre className="written" tabIndex={0} aria-label="Text of the draft">
              {d.content}
            </pre>
            {writes && d.replacedBy === null && (
              <Link className="button" to={`../drafts/new?replaces=${encodeURIComponent(d.draftId)}`}>
                Write a newer one
              </Link>
            )}
          </>
        )}
      </Load>
    </>
  );
}

export function NewDraft() {
  const replaces = new URLSearchParams(window.location.search).get("replaces");
  return (
    <>
      <ScreenTitle>{replaces === null ? "New draft" : "Newer draft"}</ScreenTitle>
      <p className="warning">{NO_EVIDENCE}</p>
      {replaces === null ? <Form /> : <Newer id={replaces} />}
    </>
  );
}

function Newer({ id }: { id: string }) {
  const before = useLoad<Full>(`/drafts/${encodeId(id)}`);
  return <Load of={before}>{(d) => <Form before={d} />}</Load>;
}

function Form({ before }: { before?: Full }) {
  const id = encodeId(useParams().assessmentId);
  const navigate = useNavigate();
  const outlines = may(useMembership(), "getDraftOutline");
  const [kind, setKind] = useState<string>(before?.kind ?? "");
  const [title, setTitle] = useState(before?.title ?? "");
  const [content, setContent] = useState(before?.content ?? "");
  const [loading, setLoading] = useState(false);
  const chosen = useRef(kind); // the kind now, also for an outline that arrives late
  const [failed, setFailed] = useState<ApiError>();
  const { submit, busy, error } = useSubmit<{ draftId: string }>(`/assessments/${id}/drafts`, (d) => {
    void navigate(`../drafts/${encodeId(d.draftId)}`);
  });
  const choose = (next: string) => {
    chosen.current = next;
    setKind(next);
  };
  const outline = async () => {
    const asked = kind;
    setLoading(true);
    setFailed(undefined);
    try {
      const o = await get<Schemas["DraftOutline"]>(`/assessments/${id}/draft-outline?kind=${asked}`);
      // Nothing that was written meanwhile is lost, and no outline of another kind comes in.
      if (chosen.current === asked) setContent((now) => (now.trim() === "" ? o.content : now));
    } catch (failure) {
      setFailed(asApiError(failure));
    }
    setLoading(false);
  };
  return (
    <form
      className="panel"
      aria-label="Draft"
      onSubmit={(e) => {
        e.preventDefault();
        if (busy) return;
        void submit({
          kind, title: title.trim(), content,
          ...(before && { replaces: before.draftId, requirementIds: before.requirementIds }),
        });
      }}
    >
      {before ? (
        <p>{label(before.kind)}</p>
      ) : (
        <SelectField label="Kind of document" value={kind} options={KINDS} onChange={choose} />
      )}
      <TextField label="Title" value={title} onChange={setTitle} />
      {!before && outlines && kind !== "" && content.trim() === "" && (
        <>
          <p className="hint">
            The platform can start the text with what is recorded about your systems. What it does not know reads “To be
            completed”.
          </p>
          <button type="button" aria-disabled={loading} onClick={() => { if (!loading) void outline(); }}>
            Start from what is recorded
          </button>
        </>
      )}
      {failed && <Failure error={failed} />}
      <TextArea label="Text" value={content} maxLength={50_000} onChange={setContent} />
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        Save the draft
      </button>
    </form>
  );
}
