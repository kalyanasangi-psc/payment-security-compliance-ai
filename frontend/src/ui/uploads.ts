/** Where a file is in its checks, in words. "accepted" says nothing about its value as evidence. */
export const STAGES: Record<string, string> = {
  awaiting_upload: "Waiting for the file",
  scanning: "Being checked for viruses",
  parsing: "Being read",
  dlp: "Being checked for card data and secrets",
  accepted: "Checks passed",
  rejected: "Rejected",
  failed: "Could not be checked",
};

const REASONS: Record<string, string> = {
  malware_detected: "A virus or other harmful content was found.",
  encrypted_content: "The file is encrypted. Send it without a password.",
  encrypted_archive: "The archive is encrypted. Send it without a password.",
  pdf_encrypted: "The PDF is encrypted. Send it without a password.",
  macro_content: "The document contains macros. Save it without them.",
  scan_heuristic: "The file is damaged or built in a suspicious way.",
  scan_limit_exceeded: "The file contains too much to be checked completely.",
  unsupported_type: "This kind of file cannot be checked.",
  type_mismatch: "The content does not fit the kind of file.",
  polyglot: "The content does not fit the kind of file.",
  binary_content: "The content does not fit the kind of file.",
  is_a_draft: "This is a draft that was prepared on the platform, and a draft is no evidence. Upload the document your company has approved.",
  too_large: "The file is too large to be checked.",
  ocr_unavailable: "Text in images cannot be read on this system.",
  ocr_failed: "The text in the images could not be read.",
  not_received_in_time: "The file did not arrive in time. Upload it again.",
};

export function reasonText(reason: string): string {
  const known = REASONS[reason];
  if (known !== undefined) return known;
  if (reason.startsWith("malformed_") || reason.endsWith("_malformed")) return "The file is damaged or incomplete.";
  if (reason.startsWith("dlp_prohibited_content")) {
    return "The file contains data that must never be stored, such as full card data, a PIN or a key.";
  }
  return "The file could not be checked. Try another format, or ask your administrator.";
}
