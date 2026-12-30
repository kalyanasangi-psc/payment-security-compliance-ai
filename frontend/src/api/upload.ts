import { ApiError, post, type Schemas } from "./client";

/** File names that can be checked, and the type each is sent as (the browser's own guess varies). */
const TYPES: Record<string, string> = {
  txt: "text/plain",
  log: "text/plain",
  yaml: "text/plain",
  yml: "text/plain",
  csv: "text/csv",
  json: "application/json",
  xml: "application/xml",
  zip: "application/zip",
  pdf: "application/pdf",
  docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  tif: "image/tiff",
  tiff: "image/tiff",
};
export const EXTENSIONS = Object.keys(TYPES).map((e) => `.${e}`);
const MAX_BYTES = 200 * 1024 * 1024;

function typeOf(file: File): string | undefined {
  return TYPES[file.name.split(".").at(-1)?.toLowerCase() ?? ""];
}

/** Why the file need not be sent at all. The checks after the upload decide in any case. */
export function unusable(file: File): string | undefined {
  if (typeOf(file) === undefined) return `This kind of file cannot be checked. Possible are: ${EXTENSIONS.join(", ")}.`;
  if (file.size === 0) return "This file is empty.";
  if (file.size > MAX_BYTES) return "This file is larger than 200 MB.";
  return undefined;
}

/** Lets Core say that it has this file already. */
async function fingerprint(file: File): Promise<string> {
  const hash = await crypto.subtle.digest("SHA-256", await file.arrayBuffer());
  return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Announces the file to Core and sends it to the address Core signed. With the same key, a second
 * try after a failure continues the first one instead of creating another upload.
 */
export async function upload(
  file: File,
  assessmentId: string,
  requirementIds: string[],
  idempotencyKey: string,
  links: { evidenceRequestId?: string; replacesEvidenceId?: string; despiteKnownFile?: boolean } = {},
): Promise<void> {
  const body = {
    assessmentId,
    requirementIds,
    fileName: file.name,
    contentType: typeOf(file),
    sizeBytes: file.size,
    sha256: await fingerprint(file),
    ...links,
  };
  let target: Schemas["PresignedUpload"];
  try {
    target = await post<Schemas["PresignedUpload"]>("/evidence/uploads", body, idempotencyKey);
  } catch (error) {
    // The file of an earlier try arrived although its answer was lost.
    if (error instanceof ApiError && error.code === "UPLOAD_NOT_AWAITING") return;
    throw error;
  }
  const form = new FormData();
  for (const [name, value] of Object.entries(target.fields)) form.append(name, value);
  form.append("file", file); // last, as S3 requires
  let answer: Response | undefined;
  try {
    // Storage gets the signed form and nothing of the session.
    answer = await fetch(target.url, { method: "POST", body: form, credentials: "omit", redirect: "error" });
  } catch {
    // Reported below.
  }
  // 409: this form was used already, so an earlier try arrived although its answer was lost.
  if (!answer?.ok && answer?.status !== 409) {
    throw new ApiError(answer?.status ?? 0, "FILE_NOT_SENT", "The file could not be sent. Please try again.");
  }
}
