import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import axe from "axe-core";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { forgetSession } from "./api/client";
import { fakeCore, LISTS, member, ORG, RECORD, uploaded } from "./test/core";

const BASE = `/organizations/${ORG}/assessments/a-1/evidence`;
const UPLOADS = "GET /assessments/a-1/evidence-uploads";
const REQUIREMENTS = {
  "GET /assessments/a-1/requirements?limit=200": {
    json: { items: [{ requirementId: "SDS-1.1" }, { requirementId: "SDS-1.2" }], nextCursor: null },
  },
};
const TARGET = "http://localhost:5173/local-upload";
const PRESIGNED = {
  status: 201,
  json: { uploadId: "u-1", url: TARGET, fields: { key: "k/1", "x-psc-signature": "s" }, expiresAt: "2026-12-28T10:00:00Z" },
};
const BROKEN = { status: 500, json: { title: "Internal error", code: "INTERNAL", correlationId: "ref-5" } };

const list = (...items: object[]) => ({ json: { items, nextCursor: null } });

function open(path: string) {
  window.history.pushState(null, "", path);
  return render(<App />);
}

async function accessible() {
  const result = await axe.run(document.body, { rules: { "color-contrast": { enabled: false } } });
  expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join()}`)).toEqual([]);
}

function choose(file: File) {
  fireEvent.change(screen.getByLabelText("File"), { target: { files: [file] } });
}

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("the list of evidence", () => {
  it("shows state, reason and who uploaded", async () => {
    fakeCore({
      ...LISTS,
      ...member("evidence_contributor"),
      [UPLOADS]: list(
        uploaded(),
        uploaded({ uploadId: "u-2", stage: "rejected", reason: "malware_detected", fileName: null, evidenceId: null, uploadedByMe: false }),
        uploaded({ uploadId: "u-3", stage: "rejected", reason: "dlp_prohibited_content", fileName: null, evidenceId: null }),
        uploaded({ uploadId: "u-4", stage: "failed", reason: "something_new", evidenceId: null }),
      ),
    });
    open(`/organizations/${ORG}/assessments/a-1`);
    fireEvent.click(await screen.findByRole("link", { name: "Evidence" }));
    expect((await screen.findByRole("link", { name: "review.csv" })).getAttribute("href")).toBe(`${BASE}/ev-1`);
    expect(screen.getByRole("cell", { name: "Checks passed" })).toBeTruthy();
    expect(screen.getByText(/virus or other harmful content/)).toBeTruthy();
    expect(screen.getByText(/must never be stored/)).toBeTruthy();
    expect(screen.getByText(/could not be checked\. Try another format/)).toBeTruthy();
    expect(screen.getByText("by a colleague")).toBeTruthy();
    expect(screen.getByText(/decided in a review/)).toBeTruthy();
    await accessible();
  });

  it("offers no upload to who may not, and says when there is nothing", async () => {
    fakeCore({ ...LISTS, ...member("readonly_auditor"), [UPLOADS]: list() });
    open(BASE);
    expect(await screen.findByText("Nothing has been uploaded yet.")).toBeTruthy();
    expect(screen.queryByRole("link", { name: "Upload evidence" })).toBeNull();
    await accessible();
  });

  it("refreshes itself while a file is checked, and then stops", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const core = fakeCore({
      ...LISTS,
      ...member("org_admin"),
      [UPLOADS]: list(uploaded({ stage: "scanning", evidenceId: null })),
    });
    const loads = () => core.calls.filter((c) => c.path === "/assessments/a-1/evidence-uploads").length;
    open(BASE);
    await screen.findByText("Being checked for viruses");
    core.routes[UPLOADS] = list(uploaded());
    await act(() => vi.advanceTimersByTimeAsync(3000));
    await screen.findByRole("cell", { name: "Checks passed" });
    const before = loads();
    expect(before).toBeGreaterThan(1);
    await act(() => vi.advanceTimersByTimeAsync(30_000));
    expect(loads()).toBe(before);
  });

  it("does not wait for a file that can no longer arrive, nor go on after a failure", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const old = new Date(Date.now() - 16 * 60_000).toISOString();
    const core = fakeCore({
      ...LISTS,
      ...member("org_admin"),
      [UPLOADS]: list(uploaded({ stage: "awaiting_upload", evidenceId: null, createdAt: old })),
    });
    const loads = () => core.calls.filter((c) => c.path === "/assessments/a-1/evidence-uploads").length;
    open(BASE);
    await screen.findByText("Waiting for the file");
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    expect(loads()).toBe(1);
    cleanup();
    core.routes[UPLOADS] = BROKEN;
    open(BASE);
    await screen.findByRole("alert");
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    expect(loads()).toBe(2);
  });
});

describe("uploading", () => {
  const core = (routes = {}) =>
    fakeCore({
      ...LISTS,
      ...REQUIREMENTS,
      ...member("evidence_contributor"),
      [UPLOADS]: list(uploaded()),
      "POST /evidence/uploads": PRESIGNED,
      [`POST ${TARGET}`]: { status: 204 },
      ...routes,
    });

  it("announces the file, sends it as signed with the file last, and shows the list", async () => {
    const calls = core();
    open(BASE);
    fireEvent.click(await screen.findByRole("link", { name: "Upload evidence" }));
    fireEvent.click(await screen.findByLabelText("SDS-1.2"));
    expect(screen.getByText(/No card numbers, PINs, passwords or keys/)).toBeTruthy();
    await accessible();
    choose(new File(["a,b"], "Review.CSV", { type: "application/vnd.ms-excel" }));
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    await screen.findByRole("link", { name: "review.csv" });
    expect(calls.posts("/evidence/uploads")[0]?.body).toEqual({
      assessmentId: "a-1",
      requirementIds: ["SDS-1.2"],
      fileName: "Review.CSV",
      contentType: "text/csv",
      sizeBytes: 3,
      sha256: "1eb7c54d52831bbfe8942af0b1c56b7409523a59ed6ca99c1174fef7eb32c1b5",
    });
    const [sent] = calls.posts(TARGET);
    expect([...(sent?.body as FormData).keys()]).toEqual(["key", "x-psc-signature", "file"]);
    expect(sent?.headers.get("X-CSRF-Token")).toBeNull();
  });

  it.each([
    ["virus.exe", "x", "This kind of file cannot be checked"],
    ["empty.csv", "", "This file is empty"],
  ])("sends nothing of %s", async (name, content, text) => {
    const calls = core();
    open(`${BASE}/new`);
    fireEvent.click(await screen.findByLabelText("SDS-1.1"));
    choose(new File([content], name));
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    expect((await screen.findByRole("alert")).textContent).toContain(text);
    expect(calls.posts("/evidence/uploads")).toEqual([]);
  });

  it("says what is missing", async () => {
    core();
    open(`${BASE}/new`);
    await screen.findByLabelText("SDS-1.1");
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    expect((await screen.findByRole("alert")).textContent).toContain("Choose a file");
    choose(new File(["a"], "a.txt"));
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    expect((await screen.findByRole("alert")).textContent).toContain("at least one requirement");
  });

  it.each(["storage", "Core"])("continues the same upload when the file could not be sent (%s knows it)", async (seenBy) => {
    const calls = core({ [`POST ${TARGET}`]: "unreachable" });
    open(`${BASE}/new`);
    fireEvent.click(await screen.findByLabelText("SDS-1.1"));
    choose(new File(["a,b"], "a.csv"));
    const button = screen.getByRole("button", { name: "Upload" });
    fireEvent.click(button);
    expect((await screen.findByRole("alert")).textContent).toContain("could not be sent");
    await accessible();
    calls.routes[`POST ${TARGET}`] = { status: 503 };
    fireEvent.click(button);
    await waitFor(() => {
      expect(calls.posts(TARGET)).toHaveLength(2);
      expect(button.getAttribute("aria-disabled")).toBe("false"); // clicks are ignored while it sends
    });
    await screen.findByRole("alert");
    // An earlier try did arrive: the storage says so, or Core when the checks have begun.
    if (seenBy === "storage") calls.routes[`POST ${TARGET}`] = { status: 409 };
    else calls.routes["POST /evidence/uploads"] = { status: 409, json: { title: "Conflict", code: "UPLOAD_NOT_AWAITING" } };
    fireEvent.click(button);
    await screen.findByRole("link", { name: "review.csv" });
    const keys = calls.posts("/evidence/uploads").map((c) => c.headers.get("Idempotency-Key"));
    expect(keys).toHaveLength(3);
    expect(new Set(keys).size).toBe(1);
  });

  it("shows why Core refused the upload", async () => {
    core({ "POST /evidence/uploads": { status: 409, json: { detail: "The assessment version is closed", code: "VERSION_IMMUTABLE" } } });
    open(`${BASE}/new`);
    fireEvent.click(await screen.findByLabelText("SDS-1.1"));
    choose(new File(["a"], "a.txt"));
    fireEvent.click(screen.getByRole("button", { name: "Upload" }));
    expect((await screen.findByRole("alert")).textContent).toContain("version is closed");
  });
});

describe("the evidence record", () => {
  it("shows the origin and what was removed", async () => {
    fakeCore({ ...LISTS, ...member("readonly_auditor"), "GET /evidence/records/ev-1": { json: RECORD } });
    open(`${BASE}/ev-1`);
    expect(await screen.findByText(/Pan \(2 places\)|Card number \(2 places\)/)).toBeTruthy();
    expect(screen.getByText("ab".repeat(32))).toBeTruthy();
    expect(screen.getByText(/does not make it sufficient evidence/)).toBeTruthy();
    await accessible();
  });

  it("does not show a record without access", async () => {
    fakeCore({ ...LISTS, ...member("org_admin") });
    open(`${BASE}/ev-9`);
    expect((await screen.findByRole("alert")).textContent).toContain("no access");
  });
});
