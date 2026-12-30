import { useState } from "react";
import { Link, useParams, useSearchParams } from "react-router";
import type { Schemas } from "../api/client";
import { useLoad } from "../api/hooks";
import { may, useMembership } from "../session";
import { age } from "../ui/age";
import { label } from "../ui/labels";
import { Load, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";
import { OfferEvidence } from "./OfferEvidence";
import { ScanResults, Text } from "./ReadEvidence";

type Dlp = NonNullable<Schemas["evidence-record.schema"]["pipeline"]["dlp"]>;

function removed(dlp: Dlp): string {
  if (dlp.outcome !== "redacted") return "Nothing";
  return `${(dlp.categories ?? []).map(label).join(", ")} (${String(dlp.redactionCount ?? 0)} places)`;
}

/** Where a piece of evidence comes from and what was done to it. */
export function EvidenceRecord() {
  const { evidenceId = "" } = useParams();
  const id = encodeId(evidenceId);
  const record = useLoad<Schemas["evidence-record.schema"]>(`/evidence/records/${id}`);
  // From a search: the page where the words were found.
  const found = Number(useSearchParams()[0].get("page"));
  const [page, setPage] = useState(found);
  const membership = useMembership();
  const reads = may(membership, "getEvidenceContent");
  return (
    <>
      <ScreenTitle>Evidence record</ScreenTitle>
      {reads && Number.isInteger(page) && page > 0 && (
        <Text evidenceId={evidenceId} page={page} setPage={setPage} />
      )}
      {reads && <ScanResults evidenceId={evidenceId} />}
      {membership.singleAssessments && record.status === "failed" && record.error.status === 404 ? (
        <p>
          This file belongs to another assessment. Only its text is open to you, and only while it is shared with yours.
        </p>
      ) : (
        <Load of={record}>
        {(r) => (
          <>
            <p>This file passed the automatic checks. That does not make it sufficient evidence.</p>
            <dl>
              <dt>Requirements</dt>
              <dd>
                {r.mappings.requirements.map((m) =>
                  reads ? (
                    <p key={m.requirementId}>
                      <Link to={`../requirements/${encodeId(m.requirementId)}/evidence/${id}`}>
                        {m.requirementId}: read the text
                      </Link>
                    </p>
                  ) : (
                    <p key={m.requirementId}>{m.requirementId}</p>
                  ),
                )}
              </dd>
              <dt>Collected</dt>
              <dd>
                {new Date(r.collectedAt).toLocaleString()} ({age(r.collectedAt)}), {label(r.collectionMethod)}
              </dd>
              {r.collectionMethod === "automatic" && (
                <>
                  <dt>Source</dt>
                  <dd>
                    {label(r.sourceSystem)}
                    {r.sourceResource !== undefined && `, ${r.sourceResource}`}
                  </dd>
                </>
              )}
              <dt>Version</dt>
              <dd>{r.evidenceVersion}</dd>
              <dt>Classification</dt>
              <dd>{label(r.classification)}</dd>
              <dt>Trust level</dt>
              <dd>{label(r.trustLevel)}</dd>
              <dt>Removed from the text</dt>
              <dd>{removed(r.pipeline.dlp)}</dd>
              <dt>Checksum of the kept text (SHA-256)</dt>
              <dd className="code">{r.integrityHash}</dd>
              <dt>Checksum of the original (SHA-256)</dt>
              <dd className="code">{r.pipeline.originalSha256 ?? "Unknown"}</dd>
            </dl>
            {r.collectionMethod !== "automatic" && may(membership, "createUpload") && (
              <p>
                <Link className="button" to={`../evidence/new?replaces=${id}`}>
                  Replace with a newer file
                </Link>
              </p>
            )}
            {may(membership, "offerEvidence") && <OfferEvidence evidenceId={r.evidenceId} version={r.evidenceVersion} requirementIds={r.mappings.requirements.map((m) => m.requirementId)} />}
            {r.evidenceVersion > 1 && <Versions evidenceId={id} />}
            <h2>What was done to the file</h2>
            <ol>
              {r.transformations.map((t) => (
                <li key={`${t.step} ${t.at}`}>
                  {label(t.step)} with {t.tool} {t.version}, {new Date(t.at).toLocaleString()}
                </li>
              ))}
            </ol>
          </>
        )}
        </Load>
      )}
    </>
  );
}

/** Earlier versions stay in the record, but only the current one counts. */
function Versions({ evidenceId }: { evidenceId: string }) {
  const versions = useLoad<Schemas["EvidenceVersionList"]>(`/evidence/records/${evidenceId}/versions`);
  return (
    <>
      <h2>Versions</h2>
      <Load of={versions}>
        {({ items }) => (
          <ul className="entries">
            {items.map((v) => (
              <li key={v.evidenceVersion}>
                <p>
                  Version {v.evidenceVersion}: {v.fileName ?? "File"}
                  {v.current ? " (current)" : ""}
                </p>
                <p className="hint">
                  {label(v.trustLevel)}, {new Date(v.acceptedAt).toLocaleString()}
                  {!v.current && ". What was recorded about it no longer counts."}
                </p>
              </li>
            ))}
          </ul>
        )}
      </Load>
    </>
  );
}
