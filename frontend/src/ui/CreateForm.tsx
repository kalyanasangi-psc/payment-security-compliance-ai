import { useEffect, useId, useRef, useState, type ReactNode } from "react";
import { useSubmit } from "../api/hooks";
import { Failure, TextField } from "./parts";

/** A form that creates one named thing, with optional further fields. */
export function CreateForm<T>(props: {
  title: string;
  nameLabel: string;
  button: string;
  path: string;
  body?: Record<string, unknown>;
  children?: ReactNode;
  /** For a form that opens on request: the keyboard continues in it. */
  takeFocus?: boolean;
  onCreated: (created: T) => void;
}) {
  const heading = useId();
  const [name, setName] = useState("");
  const form = useRef<HTMLFormElement>(null);
  const { takeFocus = false } = props;
  useEffect(() => {
    if (takeFocus) form.current?.querySelector("input")?.focus();
  }, [takeFocus]);
  const { submit, busy, error } = useSubmit<T>(props.path, (created) => {
    setName("");
    props.onCreated(created);
  });
  return (
    <form
      ref={form}
      aria-labelledby={heading}
      className="panel"
      onSubmit={(e) => {
        e.preventDefault();
        if (!busy) void submit({ ...props.body, name: name.trim() });
      }}
    >
      <h2 id={heading}>{props.title}</h2>
      <TextField label={props.nameLabel} value={name} onChange={setName} />
      {props.children}
      {error && <Failure error={error} />}
      <button type="submit" className="primary" aria-disabled={busy}>
        {props.button}
      </button>
    </form>
  );
}
