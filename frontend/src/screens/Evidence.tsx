import { useEffect } from "react";
import { Link, useParams } from "react-router";
import type { Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { may, useMembership } from "../session";
import { PagedList, ScreenTitle } from "../ui/parts";
import { reasonText, STAGES } from "../ui/uploads";
import { encodeId } from "./ids";

type Upload = Schemas["EvidenceUpload"];
const POLL_MS = 3000;
const BEING_CHECKED: Upload["stage"][] = ["scanning", "parsing", "dlp"];

/** A file still expected counts only while it can be on its way: the form is valid for 15 minutes. */
function mayChange(u: Upload): boolean {
  const expected = u.stage === "awaiting_upload" && Date.now() - Date.parse(u.createdAt) < 15 * 60_000;
  return expected || BEING_CHECKED.includes(u.stage);
}

export function Evidence() {
  const membership = useMembership();
  const id = encodeId(useParams().assessmentId);
  const pages = usePages<Upload>(`/assessments/${id}/evidence-uploads`);
  const { first } = pages;
  // Loading again shows the first page only, so whoever opened more pages is left alone.
  const onlyFirst = first.status === "ready" && pages.items.length === first.data.items.length;
  const reload = onlyFirst && pages.items.some(mayChange) ? first.reload : undefined;
  useEffect(() => {
    if (!reload) return undefined;
    const timer = setInterval(reload, POLL_MS);
    return () => {
      clearInterval(timer);
    };
  }, [reload]);
  return (
    <>
      <ScreenTitle>Evidence</ScreenTitle>
      <p>
        &ldquo;Checks passed&rdquo; means that the automatic checks found nothing against keeping the file. Whether it
        is sufficient evidence is decided in a review.
      </p>
      {may(membership, "createUpload") && (
        <p>
          <Link className="button primary" to="new">
            Upload evidence
          </Link>
        </p>
      )}
      <PagedList pages={pages} empty="Nothing has been uploaded yet.">
        {(items) => (
          <div className="scroll">
            <table>
              <caption className="visually-hidden">Uploaded files</caption>
              <thead>
                <tr>
                  <th scope="col">File</th>
                  <th scope="col">State</th>
                  <th scope="col">Requirements</th>
                  <th scope="col">Uploaded</th>
                </tr>
              </thead>
              <tbody>
                {items.map((u) => (
                  <tr key={u.uploadId}>
                    <th scope="row">
                      {u.evidenceId ? (
                        <Link to={u.evidenceId}>{u.fileName ?? "Evidence"}</Link>
                      ) : (
                        (u.fileName ?? "Name removed with the content")
                      )}
                    </th>
                    <td>
                      {STAGES[u.stage]}
                      {u.reason && <p className="hint">{reasonText(u.reason)}</p>}
                      {u.replaced && <p className="hint">Replaced by a newer version. It no longer counts.</p>}
                      {!u.replaced && (u.evidenceVersion ?? 1) > 1 && (
                        <p className="hint">Version {u.evidenceVersion}</p>
                      )}
                    </td>
                    <td>{u.requirementIds.join(", ")}</td>
                    <td>
                      {new Date(u.createdAt).toLocaleString()}
                      <p className="hint">
                        {u.collected ? "read from a connected system, asked for " : ""}
                        {u.uploadedByMe ? "by you" : "by a colleague"}
                      </p>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </PagedList>
      <p role="status" className="hint">
        {reload ? "Files are being checked. This list refreshes itself." : ""}
      </p>
    </>
  );
}
