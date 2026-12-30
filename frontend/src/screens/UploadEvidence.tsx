import { useId, useRef, useState, type ReactNode } from "react";
import { Link, useNavigate, useParams, useSearchParams } from "react-router";
import { ApiError, type Schemas } from "../api/client";
import { useAll, useLoad, usePages } from "../api/hooks";
import { EXTENSIONS, unusable, upload } from "../api/upload";
import { Failure, Load, PagedList, ScreenTitle } from "../ui/parts";
import { encodeId } from "./ids";

const MAX_REQUIREMENTS = 50;

type Request = Schemas["EvidenceRequest"];

export function UploadEvidence() {
  const [search] = useSearchParams();
  const request = search.get("request");
  const replaces = search.get("replaces");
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
      {replaces !== null ? (
        <ForReplacement id={replaces} />
      ) : request === null ? (
        <ForAnyRequirement chosen={search.get("requirement")} />
      ) : (
        <ForRequest id={request} />
      )}
    </>
  );
}

function ForAnyRequirement({ chosen }: { chosen: string | null }) {
  const requirements = usePages<Schemas["requirementStatus"]>(
    `/assessments/${encodeId(useParams().assessmentId)}/requirements?limit=200`,
  );
  return (
    <UploadForm initial={chosen === null ? [] : [chosen]}>
      {(choices) => (
        <PagedList pages={requirements} empty="This assessment has no requirements.">
          {(items) => choices(items.map((r) => r.requirementId))}
        </PagedList>
      )}
    </UploadForm>
  );
}

function ForRequest({ id }: { id: string }) {
  const requests = useAll<Request>(`/assessments/${encodeId(useParams().assessmentId)}/evidence-requests`);
  return (
    <Load of={requests}>
      {(items) => {
        const request = items.find((r) => r.evidenceRequestId === id);
        if (!request || request.status === "collected" || request.versionClosed) {
          return (
            <p role="alert">
              This request is closed, or you have no access to it. <Link to="../requests">Go to the requests</Link>
            </p>
          );
        }
        return (
          <>
            <p>
              For the request <strong>{request.title ?? request.definitionId}</strong>
            </p>
            <UploadForm initial={request.requirementIds.slice(0, MAX_REQUIREMENTS)} request={request}>
              {(choices) => choices(request.requirementIds)}
            </UploadForm>
          </>
        );
      }}
    </Load>
  );
}

function ForReplacement({ id }: { id: string }) {
  const record = useLoad<Schemas["evidence-record.schema"]>(`/evidence/records/${encodeId(id)}`);
  return (
    <Load of={record}>
      {(r) => {
        const requirements = r.mappings.requirements.map((m) => m.requirementId);
        return (
          <>
            <p>
              The file becomes version {r.evidenceVersion + 1} of this evidence. What was recorded about the earlier
              version stays readable but no longer counts, and a conclusion that relies on it has to be made again.
            </p>
            <UploadForm initial={requirements} replaces={id}>
              {() => <p>{requirements.join(", ")}</p>}
            </UploadForm>
          </>
        );
      }}
    </Load>
  );
}

function UploadForm(props: {
  initial: string[];
  replaces?: string;
  request?: Request;
  children: (choices: (requirementIds: string[]) => ReactNode) => ReactNode;
}) {
  const { organizationId, assessmentId = "" } = useParams();
  const { request } = props;
  const navigate = useNavigate();
  const fileId = useId();
  const [file, setFile] = useState<File>();
  const [chosen, setChosen] = useState<string[]>(props.initial);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const last = useRef<{ file: File; chosen: string[]; key: string; again: boolean } | undefined>(undefined);
  const problem = file && unusable(file);
  const missing =
    file === undefined
      ? "Choose a file."
      : chosen.length === 0
        ? "Choose at least one requirement."
        : chosen.length > MAX_REQUIREMENTS
          ? `Choose at most ${String(MAX_REQUIREMENTS)} requirements.`
          : undefined;

  const send = async (despiteKnownFile = false) => {
    if (busy) return;
    if (file === undefined || problem !== undefined || missing !== undefined) {
      setError(new ApiError(0, "INCOMPLETE", problem ?? missing ?? ""));
      return;
    }
    // The same file for the same requirements is the same upload, however often it is tried.
    // So is "upload it again anyway", also when it has to be tried a second time.
    if (last.current?.file !== file || last.current.chosen !== chosen || (despiteKnownFile && !last.current.again)) {
      last.current = { file, chosen, key: crypto.randomUUID(), again: despiteKnownFile };
    }
    const { key, again } = last.current;
    setBusy(true);
    setError(undefined);
    try {
      await upload(file, assessmentId, chosen, key, {
        ...(again && { despiteKnownFile: again }),
        ...(request && { evidenceRequestId: request.evidenceRequestId }),
        ...(props.replaces !== undefined && { replacesEvidenceId: props.replaces }),
      });
      await navigate(`/organizations/${encodeId(organizationId)}/assessments/${encodeId(assessmentId)}/evidence`);
    } catch (failure) {
      setBusy(false);
      setError(failure instanceof ApiError ? failure : new ApiError(0, "UNEXPECTED", "Something went wrong."));
    }
  };

  const choices = (requirementIds: string[]) =>
    requirementIds.map((id) => (
      <label key={id} className="choice">
        <input
          type="checkbox"
          checked={chosen.includes(id)}
          onChange={(e) => {
            setChosen(e.target.checked ? [...chosen, id] : chosen.filter((other) => other !== id));
          }}
        />
        {id}
      </label>
    ));

  return (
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
          {props.children(choices)}
        </fieldset>
        {error?.known ? (
          <div role="alert" className="warning">
            <p>This file was accepted as evidence for this product already.</p>
            <p>
              <Link
                to={`/organizations/${encodeId(organizationId)}/assessments/${encodeId(error.known.assessmentId)}/evidence/${encodeId(error.known.evidenceId)}`}
              >
                Open that evidence
              </Link>{" "}
              to use it, or to offer it to a linked assessment.
            </p>
            <button type="button" aria-disabled={busy} onClick={() => void send(true)}>
              Upload it again anyway
            </button>
          </div>
        ) : (
          error && <Failure error={error} />
        )}
        <button type="submit" className="primary" aria-disabled={busy}>
          Upload
        </button>
        <p role="status">{busy ? "Sending the file…" : ""}</p>
      </form>
  );
}
