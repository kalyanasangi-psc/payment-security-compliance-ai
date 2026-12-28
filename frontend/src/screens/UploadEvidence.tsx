import { useId, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router";
import { ApiError, type Schemas } from "../api/client";
import { usePages } from "../api/hooks";
import { EXTENSIONS, unusable, upload } from "../api/upload";
import { Failure, PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";

const MAX_REQUIREMENTS = 50;

export function UploadEvidence() {
  const { organizationId, assessmentId = "" } = useParams();
  const requirements = usePages<Schemas["requirementStatus"]>(
    `/assessments/${encodeId(assessmentId)}/requirements?limit=200`,
  );
  const navigate = useNavigate();
  const fileId = useId();
  const [file, setFile] = useState<File>();
  const [chosen, setChosen] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const last = useRef<{ file: File; chosen: string[]; key: string } | undefined>(undefined);
  const problem = file && unusable(file);
  const missing =
    file === undefined
      ? "Choose a file."
      : chosen.length === 0
        ? "Choose at least one requirement."
        : chosen.length > MAX_REQUIREMENTS
          ? `Choose at most ${String(MAX_REQUIREMENTS)} requirements.`
          : undefined;

  const send = async () => {
    if (busy) return;
    if (file === undefined || problem !== undefined || missing !== undefined) {
      setError(new ApiError(0, "INCOMPLETE", problem ?? missing ?? ""));
      return;
    }
    // The same file for the same requirements is the same upload, however often it is tried.
    if (last.current?.file !== file || last.current.chosen !== chosen) {
      last.current = { file, chosen, key: crypto.randomUUID() };
    }
    setBusy(true);
    setError(undefined);
    try {
      await upload(file, assessmentId, chosen, last.current.key);
      await navigate(`/organizations/${encodeId(organizationId)}/assessments/${encodeId(assessmentId)}/evidence`);
    } catch (failure) {
      setBusy(false);
      setError(failure instanceof ApiError ? failure : new ApiError(0, "UNEXPECTED", "Something went wrong."));
    }
  };

  return (
    <>
      <ScreenTitle>Upload evidence</ScreenTitle>
      <div className="warning">
        <p>
          <strong>No card numbers, PINs, passwords or keys.</strong> Remove them before you upload. Files are checked
          for them, but such a check can miss something.
        </p>
        <p>
          After the checks the original file is deleted. Only its text is kept, with card numbers and similar data
          removed.
        </p>
      </div>
      <form
        className="panel"
        aria-label="Upload evidence"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          void send();
        }}
      >
        <div className="field">
          <label htmlFor={fileId}>File</label>
          <input
            id={fileId}
            type="file"
            required
            accept={EXTENSIONS.join(",")}
            aria-describedby={`${fileId}-hint`}
            onChange={(e) => {
              setFile(e.target.files?.[0]);
              setError(undefined);
            }}
          />
          <p id={`${fileId}-hint`} className="hint">
            Text, tables, PDF, Office documents, images or a ZIP file, up to 200 MB.
          </p>
        </div>
        <fieldset>
          <legend>Requirements this file is evidence for</legend>
          <PagedList pages={requirements} empty="This assessment has no requirements.">
            {(items) =>
              items.map((r) => (
                <label key={r.requirementId} className="choice">
                  <input
                    type="checkbox"
                    checked={chosen.includes(r.requirementId)}
                    onChange={(e) => {
                      setChosen(
                        e.target.checked
                          ? [...chosen, r.requirementId]
                          : chosen.filter((other) => other !== r.requirementId),
                      );
                    }}
                  />
                  {r.requirementId}
                </label>
              ))
            }
          </PagedList>
        </fieldset>
        {error && <Failure error={error} />}
        <button type="submit" className="primary" aria-disabled={busy}>
          Upload
        </button>
        <p role="status">{busy ? "Sending the file…" : ""}</p>
      </form>
    </>
  );
}
