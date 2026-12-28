/**
 * An id from the address bar, safe inside a request path. Core answers 400 or 404 to a wrong one.
 * "." and "..", encoded or not, would change the path, so they become an id that never exists. Other
 * dots stay as they are ("SDS-1.1"): Core refuses addresses with an encoded one.
 */
export function encodeId(id: string | undefined): string {
  return id === undefined || /^\.{0,2}$/.test(id) ? "-" : encodeURIComponent(id);
}
