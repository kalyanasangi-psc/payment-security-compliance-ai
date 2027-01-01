import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, get, post, put, remove } from "./client";
import { confirmWithPasskey, type Subject } from "./passkey";

export type Loaded<T> =
  | { status: "loading"; reload: () => void }
  | { status: "failed"; error: ApiError; reload: () => void }
  | { status: "ready"; data: T; reload: () => void };

export function asApiError(error: unknown): ApiError {
  return error instanceof ApiError ? error : new ApiError(0, "UNEXPECTED", "Something went wrong.");
}

/**
 * Loads `path`; `reload` loads it again, and what is shown stays until the new answer is there, so
 * that nobody loses their place. It also works while the first answer is still on its way. An
 * answer for an earlier path is ignored.
 */
export function useLoad<T>(path: string, load: (path: string, signal: AbortSignal) => Promise<T> = get): Loaded<T> {
  const [round, setRound] = useState(0);
  const key = `${String(round)} ${path}`;
  const [result, setResult] = useState<{ key: string; path?: string; data?: T; error?: ApiError }>({ key: "" });
  useEffect(() => {
    const abort = new AbortController();
    load(path, abort.signal).then(
      (data) => {
        if (!abort.signal.aborted) setResult({ key, path, data });
      },
      (error: unknown) => {
        if (!abort.signal.aborted) setResult({ key, path, error: asApiError(error) });
      },
    );
    return () => {
      abort.abort();
    };
  }, [key, path, load]);
  const reload = useCallback(() => {
    setRound((n) => n + 1);
  }, []);
  if (result.key !== key && (result.path !== path || result.error)) return { status: "loading", reload };
  if (result.error) return { status: "failed", error: result.error, reload };
  return { status: "ready", data: result.data as T, reload };
}

interface Page<T> {
  items: T[];
  nextCursor?: string | null;
}

async function everyPage(path: string, signal: AbortSignal): Promise<unknown[]> {
  const items: unknown[] = [];
  let cursor: string | null | undefined;
  do {
    const next = cursor ? `&cursor=${encodeURIComponent(cursor)}` : "";
    const page = await get<Page<unknown>>(`${path}${path.includes("?") ? "&" : "?"}limit=200${next}`, signal);
    items.push(...page.items);
    cursor = page.nextCursor;
  } while (cursor);
  return items;
}

const noItems = () => Promise.resolve<unknown[]>([]);

/** All items of a list, for looking something up in it; none, and no request, for whoever may not read it. */
export function useAll<T>(path: string, allowed = true): Loaded<T[]> {
  return useLoad(path, allowed ? everyPage : noItems) as Loaded<T[]>;
}

export interface Pages<T> {
  first: Loaded<Page<T>>;
  items: T[];
  more: (() => void) | undefined;
  loadingMore: boolean;
  moreError: ApiError | undefined;
}

/** A list Core serves in pages; `more` is undefined on the last one. */
export function usePages<T>(path: string): Pages<T> {
  const first = useLoad<Page<T>>(path);
  const start = first.status === "ready" ? first.data : undefined;
  const [rest, setRest] = useState<{ of: Page<T> | undefined; items: T[]; next: string | null }>({
    of: undefined,
    items: [],
    next: null,
  });
  const [loadingMore, setLoadingMore] = useState(false);
  const [moreError, setMoreError] = useState<ApiError>();
  // Pages loaded for an earlier list do not belong to this one.
  const mine = rest.of === start && start !== undefined;
  const loaded = mine ? rest.items : [];
  const next = mine ? rest.next : (start?.nextCursor ?? null);
  const more = async (cursor: string) => {
    setLoadingMore(true);
    setMoreError(undefined);
    try {
      const joiner = path.includes("?") ? "&" : "?";
      const page = await get<Page<T>>(`${path}${joiner}cursor=${encodeURIComponent(cursor)}`);
      setRest({ of: start, items: [...loaded, ...page.items], next: page.nextCursor ?? null });
    } catch (error) {
      setMoreError(asApiError(error));
    } finally {
      setLoadingMore(false);
    }
  };
  return {
    first,
    items: [...(start?.items ?? []), ...loaded],
    more: next === null ? undefined : () => void more(next),
    loadingMore,
    moreError,
  };
}

/** What a change needs besides its content. */
export interface Terms {
  /** The state the change applies to; Core refuses it (412) if someone else changed it since. */
  etag?: string;
  /** For a step that only a passkey can confirm. */
  approval?: Subject;
  /** A secret field that the passkey does not cover: a short one could be guessed from the digest. */
  unsigned?: string;
  /** Takes something away instead of sending a form. */
  remove?: boolean;
  /** Sets something that can be repeated without harm. */
  put?: boolean;
}

/** Sends a form. The same content sent again after a failure keeps its idempotency key. */
export function useSubmit<T>(path: string, done: (created: T) => void, terms: Terms = {}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError>();
  const last = useRef<{ content: string; key: string } | undefined>(undefined);
  const submit = async (body: unknown) => {
    const { etag, approval, unsigned } = terms;
    const content = `${path} ${etag ?? ""} ${JSON.stringify(body)}`;
    if (last.current?.content !== content) {
      last.current = { content, key: crypto.randomUUID() };
    }
    setBusy(true);
    setError(undefined);
    try {
      const headers: Record<string, string> = etag === undefined ? {} : { "If-Match": etag };
      if (approval) {
        // What is confirmed is this request in this state, and nothing else (ADR-0025 amendment 1).
        const covered =
          unsigned === undefined
            ? body
            : Object.fromEntries(Object.entries(body as object).filter(([name]) => name !== unsigned));
        const confirmed = etag === undefined ? covered : { ifMatch: etag, request: covered };
        headers["X-Step-Up-Assertion"] = await confirmWithPasskey(approval, confirmed);
      }
      const created = terms.remove
        ? ((await remove(path, headers)) as T)
        : terms.put
          ? await put<T>(path, body, headers)
          : await post<T>(path, body, last.current.key, headers);
      last.current = undefined;
      setBusy(false);
      done(created);
    } catch (failure) {
      setBusy(false);
      setError(asApiError(failure));
    }
  };
  return { submit, busy, error };
}
