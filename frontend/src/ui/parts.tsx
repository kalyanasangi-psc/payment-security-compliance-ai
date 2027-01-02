import { useEffect, useId, useRef, type ReactNode } from "react";
import type { ApiError, Schemas } from "../api/client";
import type { Loaded, Pages } from "../api/hooks";
import { type Allowed, rolesFor, useMembership } from "../session";
import { label } from "./labels";
import { known, reason } from "./reasons";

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
    error.reasons.length > 0
      ? undefined
      : (known(error.code) ??
        (error.status === 403
          ? "You are not allowed to do this."
          : error.status === 404
            ? "This does not exist, or you have no access to it."
            : error.status === 412
              ? `${error.message.replace(/\.$/, "")}. Load the page again and check it.`
              : error.message));
  return (
    <div role="alert" className="failure">
      {text !== undefined && <p>{text}</p>}
      <Reasons of={error.reasons} />
      {error.reference !== undefined && <p className="hint">Reference: {error.reference}</p>}
      {retry && (
        <button type="button" onClick={retry}>
          Try again
        </button>
      )}
    </div>
  );
}

/** Instead of a button that is not for this person: who can do it, and as whom they are signed in. */
export function OnlyFor({ action, what }: { action: Allowed; what: string }) {
  const { roles } = useMembership();
  const names = (codes: readonly string[]) => codes.map(label).join(", ");
  return (
    <p className="hint">
      Only these roles can {what}: {names(rolesFor(action))}. You are signed in as: {names(roles)}.
    </p>
  );
}

/** Why something was refused, lowered or cannot be done yet. */
export function Reasons({ of }: { of: Schemas["Violation"][] }) {
  if (of.length === 0) return null;
  return (
    <ul>
      {of.map((v) => (
        <li key={v.code}>{reason(v)}</li>
      ))}
    </ul>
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

export function TextField(props: {
  label: string;
  value: string;
  type?: "text" | "email" | "url" | "password";
  maxLength?: number;
  hint?: string;
  optional?: boolean;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <input
        id={id}
        type={props.type ?? "text"}
        required={!props.optional}
        maxLength={props.maxLength ?? 200}
        autoComplete={props.type === "password" ? "new-password" : "off"}
        aria-describedby={props.hint === undefined ? undefined : `${id}-hint`}
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      />
      {props.hint !== undefined && (
        <p id={`${id}-hint`} className="hint">
          {props.hint}
        </p>
      )}
    </div>
  );
}

/** Text of several lines that goes to colleagues; Core refuses card numbers and the like in it. */
export function TextArea(props: {
  label: string;
  value: string;
  required?: boolean;
  maxLength?: number;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="field wide">
      <label htmlFor={id}>{props.label}</label>
      <textarea
        id={id}
        rows={3}
        required={props.required ?? true}
        maxLength={props.maxLength ?? 2000}
        aria-describedby={`${id}-hint`}
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      />
      <p id={`${id}-hint`} className="hint">
        No card numbers, PINs, passwords or keys.
      </p>
    </div>
  );
}

/** Several of a list, as checkboxes. */
export function Choices(props: {
  legend: string;
  options: { value: string; text: string }[];
  chosen: string[];
  onChange: (chosen: string[]) => void;
}) {
  return (
    <fieldset>
      <legend>{props.legend}</legend>
      {props.options.map((o) => (
        <label key={o.value} className="choice">
          <input
            type="checkbox"
            checked={props.chosen.includes(o.value)}
            onChange={(e) => {
              props.onChange(e.target.checked ? [...props.chosen, o.value] : props.chosen.filter((v) => v !== o.value));
            }}
          />
          {o.text}
        </label>
      ))}
    </fieldset>
  );
}

export function NumberField(props: { label: string; value: string; min?: number; onChange: (value: string) => void }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <input
        id={id}
        type="number"
        step={1}
        min={props.min ?? -999_999_999}
        max={999_999_999}
        required
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      />
    </div>
  );
}

export function DateField(props: {
  label: string;
  value: string;
  min?: string;
  max?: string;
  /** False for a filter. */
  required?: boolean;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <input
        id={id}
        type="date"
        required={props.required ?? true}
        min={props.min}
        max={props.max}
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
  /** For a filter: the text for no choice, which is then allowed. */
  empty?: string;
  onChange: (value: string) => void;
}) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{props.label}</label>
      <select
        id={id}
        required={props.empty === undefined}
        value={props.value}
        onChange={(e) => {
          props.onChange(e.target.value);
        }}
      >
        <option value="">{props.empty ?? "Choose…"}</option>
        {props.options.map((o) => (
          <option key={o.value} value={o.value}>
            {o.text}
          </option>
        ))}
      </select>
    </div>
  );
}
