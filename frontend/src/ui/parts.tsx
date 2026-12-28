import { useEffect, useId, useRef, type ReactNode } from "react";
import type { ApiError } from "../api/client";
import type { Loaded, Pages } from "../api/hooks";

/** The heading of a screen: names the browser tab and takes the focus after a change of screen. */
export function ScreenTitle({ children }: { children: string }) {
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    document.title = `${children} · Compliance AI Platform`;
    heading.current?.focus();
  }, [children]);
  return (
    <h1 ref={heading} tabIndex={-1}>
      {children}
    </h1>
  );
}

export function Failure({ error, retry }: { error: ApiError; retry?: () => void }) {
  const text =
    error.status === 403
      ? "You are not allowed to do this."
      : error.status === 404
        ? "This does not exist, or you have no access to it."
        : error.message;
  return (
    <div role="alert" className="failure">
      <p>{text}</p>
      {error.reference !== undefined && <p className="hint">Reference: {error.reference}</p>}
      {retry && (
        <button type="button" onClick={retry}>
          Try again
        </button>
      )}
    </div>
  );
}

/** Shows what is loaded, or that it is loading or failed. */
export function Load<T>({ of, children }: { of: Loaded<T>; children: (data: T) => ReactNode }) {
  if (of.status === "loading") return <p role="status">Loading…</p>;
  if (of.status === "failed") return <Failure error={of.error} retry={of.reload} />;
  return children(of.data);
}

/** The items of a paged list, with a button for the next page. */
export function PagedList<T>(props: { pages: Pages<T>; empty: string; children: (items: T[]) => ReactNode }) {
  const { pages, empty, children } = props;
  return (
    <Load of={pages.first}>
      {() => (
        <>
          {pages.items.length === 0 ? <p>{empty}</p> : children(pages.items)}
          {pages.moreError && <Failure error={pages.moreError} />}
          {pages.more && (
            <button type="button" onClick={pages.more} disabled={pages.loadingMore}>
              Show more
            </button>
          )}
        </>
      )}
    </Load>
  );
}

export function TextField(props: { label: string; value: string; onChange: (value: string) => void }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <input
        id={id}
        type="text"
        required
        maxLength={200}
        autoComplete="off"
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      />
    </div>
  );
}

export function DateField(props: { label: string; value: string; min?: string; onChange: (value: string) => void }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <input
        id={id}
        type="date"
        required
        min={props.min}
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      />
    </div>
  );
}

export function SelectField(props: {
  label: string;
  value: string;
  options: { value: string; text: string }[];
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <select
        id={id}
        required
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      >
        <option value="">Choose…</option>
        {props.options.map((o) => (
          <option key={o.value} value={o.value}>
            {o.text}
          </option>
        ))}
      </select>
    </div>
  );
}
