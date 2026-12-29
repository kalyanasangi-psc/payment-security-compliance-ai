import { useId, useState, type ReactNode } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { useSubmit } from "../api/hooks";
import { may, useMembership } from "../session";
import { Failure, ScreenTitle, SelectField } from "../ui/parts";
import { encodeId } from "./ids";

type Evidence = Schemas["EvidenceSearchResult"];
type Guidance = Schemas["KnowledgeSearchResult"];

const HINT =
  "Finds pages with these words, the ones with all of them first. Put words in quotation marks to find them side by side.";

/** Evidence of every assessment this person may open. */
export function CompanySearch() {
  return (
    <>
      <ScreenTitle>Search evidence</ScreenTitle>
      <p>Searches the text of the current evidence in all assessments you may open.</p>
      <EvidenceSearch showAssessment />
    </>
  );
}

/** Evidence, or the guidance of the compliance pack: never both in one list. */
export function AssessmentSearch() {
  const { assessmentId = "" } = useParams();
  const reads = may(useMembership(), "searchEvidence");
  const [where, setWhere] = useState(reads ? "evidence" : "guidance");
  return (
    <>
      <ScreenTitle>Search</ScreenTitle>
      {reads && (
        <SelectField
          label="Search in"
          value={where}
          options={[
            { value: "evidence", text: "Evidence of this assessment" },
            { value: "guidance", text: "Guidance of the compliance pack" },
          ]}
          onChange={setWhere}
        />
      )}
      {where === "evidence" ? (
        <EvidenceSearch assessmentId={assessmentId} />
      ) : (
        <GuidanceSearch assessmentId={assessmentId} />
      )}
    </>
  );
}

function EvidenceSearch({ assessmentId, showAssessment }: { assessmentId?: string; showAssessment?: boolean }) {
  return (
    <SearchForm<Evidence>
      path="/evidence/search"
      body={assessmentId === undefined ? {} : { assessmentId }}
      count={(r) => r.items.length}
    >
      {(r) => (
        <>
          {r.notSearchable > 0 && (
            <p className="warning">
              {r.notSearchable === 1 ? "1 file was" : `${String(r.notSearchable)} files were`} not searched: just
              received, or the text cannot be shown.
            </p>
          )}
          <ul className="entries" aria-label="Pages found, best first">
            {r.items.map((i) => (
              <li key={`${i.evidenceId} ${String(i.page)}`}>
                <p>
                  <Link
                    to={`/organizations/${encodeId(i.organizationId)}/assessments/${encodeId(i.assessmentId)}/evidence/${encodeId(i.evidenceId)}?page=${String(i.page)}`}
                  >
                    {i.fileName ?? "File"}, page {i.page}
                  </Link>
                </p>
                <p className="hint">
                  {showAssessment && `${i.assessmentName}, `}received {new Date(i.receivedAt).toLocaleDateString()}
                </p>
                <blockquote className="written">{i.text}</blockquote>
              </li>
            ))}
          </ul>
        </>
      )}
    </SearchForm>
  );
}

function GuidanceSearch({ assessmentId }: { assessmentId: string }) {
  return (
    <SearchForm<Guidance>
      path={`/assessments/${encodeId(assessmentId)}/knowledge/search`}
      body={{}}
      count={(r) => (r.available ? r.items.length : undefined)}
    >
      {(r) =>
        r.available ? (
          <ul className="entries" aria-label="Sections found, best first">
            {r.items.map((i) => (
              <li key={i.ref}>
                <h2>{i.heading}</h2>
                <p className="hint">
                  {i.documentTitle} {i.documentVersion}, {i.source}. It explains requirements and is no evidence.
                </p>
                <p className="written">{i.text}</p>
              </li>
            ))}
          </ul>
        ) : (
          <p>The licence of this compliance pack does not permit showing its texts.</p>
        )
      }
    </SearchForm>
  );
}

function SearchForm<T>(props: {
  path: string;
  body: object;
  /** Undefined if nothing was searched. */
  count: (result: T) => number | undefined;
  children: (result: T) => ReactNode;
}) {
  const id = useId();
  const [query, setQuery] = useState("");
  const [asked, setAsked] = useState("");
  const [result, setResult] = useState<T>();
  const { submit, busy, error } = useSubmit<T>(props.path, setResult);
  const words = query.trim();
  const count = result === undefined ? undefined : props.count(result);
  return (
    <>
      <form
        role="search"
        onSubmit={(e) => {
          e.preventDefault();
          if (busy || words === "") return;
          setAsked(words);
          setResult(undefined);
          void submit({ ...props.body, query: words });
        }}
      >
        <div className="field">
          <label htmlFor={id}>Words</label>
          <input
            id={id}
            type="search"
            required
            maxLength={500}
            autoComplete="off"
            aria-describedby={`${id}-hint`}
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
            }}
          />
          <p id={`${id}-hint`} className="hint">
            {HINT}
          </p>
        </div>
        <button className="primary" aria-disabled={busy}>
          Search
        </button>
      </form>
      {error && <Failure error={error} />}
      <p role="status">
        {busy
          ? "Searching…"
          : count === undefined
            ? ""
            : count === 0
              ? `Nothing was found for “${asked}”. That does not mean the evidence is missing: other words may be used in it.`
              : `The best ${String(count)} for “${asked}”`}
      </p>
      {result !== undefined && props.children(result)}
    </>
  );
}
