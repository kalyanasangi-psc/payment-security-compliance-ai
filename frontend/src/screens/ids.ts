/** An id from the address bar, safe inside a request path. Core answers 400 or 404 to a wrong one. */
export function encodeId(id: string | undefined): string {
  return encodeURIComponent(id ?? "").replaceAll(".", "%2E");
}
