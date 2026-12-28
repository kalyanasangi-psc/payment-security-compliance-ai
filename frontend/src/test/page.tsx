import { fireEvent, render, screen } from "@testing-library/react";
import axe from "axe-core";
import { expect, vi } from "vitest";
import { App } from "../App";
import { digest } from "../api/passkey";
import { fakeCore, LISTS, member } from "./core";

export function core(role: string, routes: Parameters<typeof fakeCore>[0] = {}) {
  return fakeCore({ ...LISTS, ...member(role), ...routes });
}
export function open(path: string) {
  window.history.pushState(null, "", path);
  render(<App />);
}
export async function accessible() {
  const result = await axe.run(document.body, { rules: { "color-contrast": { enabled: false } } });
  expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join()}`)).toEqual([]);
}
export function fill(name: string, value: string) {
  fireEvent.change(screen.getByLabelText(name), { target: { value } });
}
export const click = (name: string | RegExp) => fireEvent.click(screen.getByRole("button", { name }));

export const CHALLENGE = "POST /step-up/challenges";
export const ASSERTION = { id: "k-1", type: "public-key" };

/** Stands in for the browser's passkey dialog; null = the person closed it. */
export function passkeys(answer: object | null = ASSERTION) {
  const asked = vi.fn(() =>
    answer ? Promise.resolve(answer) : Promise.reject(new DOMException("closed", "NotAllowedError")),
  );
  const same = (options: unknown) => options;
  vi.stubGlobal("PublicKeyCredential", { parseRequestOptionsFromJSON: same, parseCreationOptionsFromJSON: same });
  Object.defineProperty(navigator, "credentials", { configurable: true, value: { get: asked, create: asked } });
  return asked;
}
export const challenge = { [CHALLENGE]: { status: 201, json: { publicKeyOptions: { challenge: "c" } } } };
export const assertion = btoa(JSON.stringify(ASSERTION)).replaceAll("=", "");

/** The confirmation was asked for exactly the request that was sent. */
export async function signedWhatWasSent(calls: ReturnType<typeof fakeCore>, path: string, subject: Parameters<typeof digest>[0]) {
  const sent = calls.posts(path)[0];
  expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(assertion);
  const ifMatch = sent?.headers.get("If-Match");
  expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({
    ...subject,
    resourceDigest: await digest(subject, { ifMatch, request: sent?.body }),
  });
  return sent;
}
