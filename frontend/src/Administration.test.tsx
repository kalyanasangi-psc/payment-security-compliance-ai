import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { forgetSession } from "./api/client";
import { digest } from "./api/passkey";
import { ORG } from "./test/core";
import { accessible, ASSERTION, CHALLENGE, click, core, fill, open, passkeys } from "./test/page";

const page = (...items: object[]) => ({ json: { items, nextCursor: null } });
const challenge = { [CHALLENGE]: { status: 201, json: { publicKeyOptions: {} } } };
const unread = (count: number, more = false) => ({ json: { count, more } });

function notice(changes: object = {}) {
  return {
    notificationId: "n-1",
    kind: "review_waiting",
    text: "A decision waits for you (requirement SDS-1.1)",
    subjectKind: "review_task",
    subjectId: "r-1",
    assessmentId: "a-1",
    organizationId: ORG,
    requirementId: "SDS-1.1",
    createdAt: "2026-12-29T10:00:00Z",
    read: false,
    ...changes,
  };
}

function person(changes: object = {}) {
  return {
    membershipId: "m-2",
    userId: "u-2",
    email: "colleague@one.example.test",
    kind: "member",
    roles: ["product_owner"],
    validTo: "2027-06-30T12:00:00Z",
    activeCredentials: 1,
    productIds: null,
    ended: false,
    ...changes,
  };
}

const invitation = (changes: object = {}) => ({
  invitationId: "i-1",
  email: "assessor@firm.example.test",
  kind: "external_assessor",
  roles: ["external_assessor"],
  productIds: ["p-1"],
  validTo: "2027-02-01T12:00:00Z",
  expiresAt: "2027-01-05T12:00:00Z",
  expired: false,
  createdBy: "admin@one.example.test",
  createdAt: "2026-12-29T10:00:00Z",
  ...changes,
});

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

/** The passkey was asked for exactly this request without a state to match. */
async function confirmed(calls: ReturnType<typeof core>, path: string, method: string, subject: Parameters<typeof digest>[0]) {
  await waitFor(() => {
    expect(calls.calls.some((c) => c.path === path && c.method === method)).toBe(true);
  });
  const sent = calls.calls.find((c) => c.path === path && c.method === method);
  expect(sent?.headers.get("X-Step-Up-Assertion")).toBe(
    btoa(JSON.stringify(ASSERTION)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", ""),
  );
  expect(calls.posts("/step-up/challenges")[0]?.body).toEqual({
    ...subject,
    resourceDigest: await digest(subject, sent?.body ?? {}),
  });
  return sent;
}

describe("notifications", () => {
  it("shows how many are new, leads to the subject and marks it as read", async () => {
    let left = 2;
    const calls = core("compliance_manager", {
      "GET /notifications/unread": () => unread(left),
      "GET /notifications": page(
        notice(),
        notice({ notificationId: "n-2", subjectKind: "evidence_upload", text: "A file you uploaded was not accepted" }),
        notice({ notificationId: "n-3", subjectKind: "agent_run", text: "An AI run you started has finished", read: true }),
        notice({ notificationId: "n-4", subjectKind: "remediation", subjectId: "x-1", text: "Measure", read: true }),
        notice({ notificationId: "n-5", subjectKind: "evidence_request", organizationId: null, text: "Without a place", read: true }),
      ),
      "PUT /notifications/n-1/read": () => {
        left = 1;
        return { status: 204 };
      },
    });
    open("/notifications");
    expect(await screen.findByRole("link", { name: "Notifications (2 new)" })).toBeTruthy();
    const first = await screen.findByRole("link", { name: /^A decision waits/ });
    expect(first.getAttribute("href")).toBe("/reviews/r-1");
    const base = `/organizations/${ORG}/assessments/a-1`;
    const goes = (name: string) => screen.getByRole("link", { name }).getAttribute("href");
    expect(goes("A file you uploaded was not accepted")).toBe(`${base}/evidence`);
    expect(goes("An AI run you started has finished")).toBe(`${base}/ai`);
    expect(goes("Measure")).toBe(`${base}/measures/x-1`);
    expect(screen.getByText("Without a place").closest("a")).toBeNull();
    expect(screen.getAllByText("New:")).toHaveLength(2);
    await accessible();
    fireEvent.click(first);
    expect(await screen.findByRole("link", { name: "Notifications (1 new)" })).toBeTruthy();
    expect(calls.calls.filter((c) => c.method === "PUT")).toHaveLength(1);
  });

  it("marks all as read", async () => {
    let read = false;
    core("product_owner", {
      "GET /notifications/unread": () => (read ? unread(0) : unread(100, true)),
      "GET /notifications": () => page(notice({ read })),
      "PUT /notifications/read": () => {
        read = true;
        return { status: 204 };
      },
    });
    open("/notifications");
    expect(await screen.findByRole("link", { name: "Notifications (100+ new)" })).toBeTruthy();
    click("Mark all as read");
    expect(await screen.findByRole("link", { name: "Notifications" })).toBeTruthy();
    await waitFor(() => {
      expect(screen.queryByRole("button", { name: "Mark all as read" })).toBeNull();
    });
  });

  it("switches an email off, but never a security email", async () => {
    const items = (email: boolean) => ({
      json: {
        emailEnabled: false,
        items: [
          { kind: "due_soon", text: "Something is due soon", email, changeable: true },
          { kind: "key_suspended", text: "A key was suspended", email: true, changeable: false },
        ],
      },
    });
    const calls = core("product_owner", {
      "GET /notification-preferences": items(true),
      "PATCH /notification-preferences": items(false),
    });
    open("/notifications/settings");
    const due = await screen.findByRole<HTMLInputElement>("checkbox", { name: "Something is due soon" });
    expect(screen.getByRole<HTMLInputElement>("checkbox", { name: /A key was suspended/ }).disabled).toBe(true);
    expect(screen.getByText(/sends no emails/)).toBeTruthy();
    fireEvent.click(due);
    await waitFor(() => {
      expect(screen.getByRole<HTMLInputElement>("checkbox", { name: "Something is due soon" }).checked).toBe(false);
    });
    expect(calls.calls.find((c) => c.method === "PATCH")?.body).toEqual({ email: { due_soon: false } });
    await accessible();
  });
});

describe("administration", () => {
  it("shows each role its parts", async () => {
    core("security_manager", { "GET /audit-events": page() });
    open("/administration");
    await screen.findByRole("heading", { name: "Activity log" });
    const tabs = within(screen.getByRole("navigation", { name: "Administration" }));
    expect(tabs.getAllByRole("link").map((l) => l.textContent)).toEqual(["Activity log"]);
    expect(screen.queryByLabelText("Person")).toBeNull();
    cleanup();
    forgetSession();
    core("compliance_manager", { "GET /memberships": page(person()) });
    open("/administration");
    await screen.findByRole("rowheader", { name: /colleague/ });
    expect(screen.queryByRole("link", { name: "Invite somebody" })).toBeNull();
    expect(screen.queryByRole("button", { name: /Withdraw/ })).toBeNull();
    cleanup();
    forgetSession();
    core("product_owner");
    open("/organizations");
    await screen.findByRole("heading", { name: "Organisations" });
    expect(screen.queryByRole("link", { name: "Administration" })).toBeNull();
  });

  it("withdraws somebody's access with the passkey, never one's own", async () => {
    passkeys();
    const calls = core("org_admin", {
      ...challenge,
      "GET /memberships": page(
        person({ productIds: ["p-1", "p-2"] }),
        person({ membershipId: "m-1", userId: "u-1", email: "me@one.example.test" }),
        person({ membershipId: "m-3", userId: "u-3", email: "former@one.example.test", ended: true }),
      ),
      "DELETE /memberships/m-2": { status: 204 },
    });
    open("/administration/people");
    expect((await screen.findByRole("rowheader", { name: /colleague/ })).closest("tr")?.textContent).toContain("2 products");
    expect(screen.getAllByRole("button", { name: /^Withdraw/ })).toHaveLength(1);
    await accessible();
    click("Withdraw the access of colleague@one.example.test");
    await screen.findByText(/loses access to this company now/);
    click("Confirm with your passkey");
    await confirmed(calls, "/memberships/m-2", "DELETE", {
      action: "revokeMembership",
      resourceType: "membership",
      resourceId: "m-2",
    });
    expect(await screen.findByText("The access of colleague@one.example.test was withdrawn.")).toBeTruthy();
  });

  it("invites a guest for some products only, with the roles a guest can have", async () => {
    passkeys();
    const calls = core("org_admin", {
      ...challenge,
      [`GET /organizations/${ORG}/products?limit=200`]: page({ productId: "p-1", name: "Checkout" }),
      "POST /memberships": { status: 201, json: { invitationId: "i-1" } },
      "GET /invitations": page(invitation()),
    });
    open("/administration/people/invite");
    fireEvent.change(await screen.findByLabelText("Email address"), { target: { value: "assessor@firm.example.test" } });
    fill("Who is it?", "external_assessor");
    expect(screen.queryByRole("checkbox", { name: "Administrator" })).toBeNull();
    fireEvent.click(screen.getByRole("checkbox", { name: "External assessor" }));
    const until = new Date(Date.now() + 30 * 86_400_000).toLocaleDateString("sv");
    fill("Last day of access", until);
    fireEvent.click(screen.getByRole("checkbox", { name: "Only for some products" }));
    // Nothing chosen yet: nothing is sent.
    fireEvent.submit(screen.getByRole("form", { name: "Invitation" }));
    expect(calls.posts("/memberships")).toHaveLength(0);
    fireEvent.click(await screen.findByRole("checkbox", { name: "Checkout" }));
    await accessible();
    click("Confirm with your passkey");
    const sent = await confirmed(calls, "/memberships", "POST", {
      action: "grantMembership",
      resourceType: "memberships",
      resourceId: "new",
    });
    expect(sent?.body).toEqual({
      email: "assessor@firm.example.test",
      kind: "external_assessor",
      roles: ["external_assessor"],
      validTo: new Date(`${until}T23:59:59`).toISOString(),
      scope: { productIds: ["p-1"] },
    });
    expect(await screen.findByRole("heading", { name: "Open invitations" })).toBeTruthy();
  });

  it("does not limit an administrator to products", async () => {
    core("org_admin");
    open("/administration/people/invite");
    fireEvent.click(await screen.findByRole("checkbox", { name: "Only for some products" }));
    fill("Who is it?", "member");
    fireEvent.click(screen.getByRole("checkbox", { name: "Administrator" }));
    expect(screen.queryByRole("checkbox", { name: "Only for some products" })).toBeNull();
    expect(screen.getByText(/as Administrator, to everything/)).toBeTruthy();
  });

  it("lists and withdraws invitations", async () => {
    let open_ = true;
    core("org_admin", {
      "GET /invitations": () => (open_ ? page(invitation({ expired: true })) : page()),
      "DELETE /invitations/i-1": () => {
        open_ = false;
        return { status: 204 };
      },
    });
    open("/administration/invitations");
    expect(await screen.findByRole("cell", { name: "Expired" })).toBeTruthy();
    await accessible();
    click("Withdraw the invitation of assessor@firm.example.test");
    expect(await screen.findByText("No invitation is open.")).toBeTruthy();
  });

  it("decides about a lost passkey with how the person was checked", async () => {
    passkeys();
    const request = { recoveryRequestId: "q-1", userId: "u-2", email: "colleague@one.example.test", requestedAt: "2026-12-29T10:00:00Z" };
    const calls = core("org_admin", {
      ...challenge,
      "GET /step-up-recovery-requests": {
        json: [
          { ...request, status: "pending" },
          { ...request, recoveryRequestId: "q-0", status: "rejected" },
        ],
      },
      "POST /step-up-recovery-requests/q-1/decision": { status: 201, json: {} },
    });
    open("/administration/key-recovery");
    fireEvent.change(await screen.findByLabelText("Decision"), { target: { value: "approve" } });
    fill("How did you check who is asking?", "video_call");
    fill("What did you check, and when?", "Call today, badge shown ");
    await accessible();
    click("Confirm with your passkey");
    const sent = await confirmed(calls, "/step-up-recovery-requests/q-1/decision", "POST", {
      action: "decideStepUpRecovery",
      resourceType: "recovery_request",
      resourceId: "q-1",
    });
    expect(sent?.body).toEqual({
      decision: "approve",
      outOfBandVerification: { method: "video_call", reference: "Call today, badge shown" },
    });
    expect(await screen.findByText(/can add a new passkey in 24 hours/)).toBeTruthy();
  });

  it("filters the activity log", async () => {
    const event = { seq: 7, occurredAt: "2026-12-29T10:00:00Z", action: "createOrganization", outcome: "success" };
    const calls = core("org_admin", {
      "GET /memberships?limit=200": page(person()),
      "GET /audit-events": page(
        { ...event, actorUserId: "u-2", actor: "colleague@one.example.test", subjectType: "organization", subjectId: "o-1" },
        { ...event, seq: 6, actorUserId: "u-9", actor: null, action: "login" },
        { ...event, seq: 5, actorUserId: null, actor: null, action: "logout" },
      ),
      "GET /audit-events?actorUserId=u-2": page(event),
      "GET /audit-events?actorUserId=u-2&outcome=denied": page(),
    });
    open("/administration/activity");
    expect(await screen.findByRole("rowheader", { name: "Create organization" })).toBeTruthy();
    expect(screen.getByRole("cell", { name: "Somebody without access" })).toBeTruthy();
    expect(screen.getByRole("cell", { name: "The platform" })).toBeTruthy();
    await screen.findByRole("option", { name: "colleague@one.example.test" });
    await accessible();
    fill("Person", "u-2");
    fill("Result", "denied");
    expect(await screen.findByText("Nothing was found.")).toBeTruthy();
    fill("Until", "2026-12-31");
    await waitFor(() => {
      const last = calls.calls.at(-1)?.path ?? "";
      expect(new URLSearchParams(last.split("?")[1]).get("to")).toBe(new Date("2027-01-01T00:00:00").toISOString());
    });
  });
});

describe("my companies", () => {
  it("accepts an invitation and enters another company with the passkey", async () => {
    passkeys();
    const calls = core("org_admin", {
      ...challenge,
      "GET /me/invitations": {
        json: [{ ...invitation(), tenantName: "Host company" }],
      },
      "POST /me/invitations/i-1/acceptance": { status: 201, json: {} },
      "POST /auth/active-membership": { status: 403, json: { code: "STEP_UP_INVALID", title: "No" } },
    });
    open("/invitations");
    await screen.findByText("I accept the invitation of Host company.");
    await accessible();
    click("Confirm with your passkey");
    await confirmed(calls, "/me/invitations/i-1/acceptance", "POST", {
      action: "acceptInvitation",
      resourceType: "invitation",
      resourceId: "i-1",
    });
    expect(await screen.findByText(/You accepted the invitation/)).toBeTruthy();
    expect(screen.getByText("You are working here now.")).toBeTruthy();
    click("Go to Other company");
    const enter = within(await screen.findByRole("form", { name: "Enter Other company" }));
    fireEvent.click(await enter.findByRole("button", { name: "Confirm with your passkey" }));
    await waitFor(() => {
      expect(calls.posts("/auth/active-membership")[0]?.body).toEqual({ membershipId: "m-0" });
    });
    expect(await enter.findByText(/passkey was not accepted/)).toBeTruthy();
  });

  it("asks the administrators for a new passkey", async () => {
    const calls = core("product_owner", { "POST /me/step-up-recovery": { status: 201, json: {} } });
    open("/passkeys");
    fireEvent.click(await screen.findByText("I lost my passkey"));
    fill("What happened?", "Lost my laptop");
    fireEvent.submit(screen.getByRole("form", { name: "I lost my passkey", hidden: true }));
    expect(await screen.findByText(/Your administrators were told/)).toBeTruthy();
    expect(calls.posts("/me/step-up-recovery")[0]?.body).toEqual({ reason: "Lost my laptop" });
  });
});
