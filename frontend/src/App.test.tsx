import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import axe from "axe-core";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { forgetSession } from "./api/client";
import { ASSESSMENT, fakeCore, LISTS, member, ORG, SWITCHED } from "./test/core";

const REFUSED = { status: 403, json: { title: "Forbidden", code: "FORBIDDEN", correlationId: "ref-9" } };
const BROKEN = { status: 500, json: { title: "Internal error", code: "INTERNAL", correlationId: "ref-5" } };
const ENDED = { status: 401, json: { title: "Sign-in required", code: "UNAUTHENTICATED" } };

function open(path: string) {
  window.history.pushState(null, "", path);
  return render(<App />);
}

async function title(text: string) {
  return screen.findByRole("heading", { level: 1, name: text });
}

/** Color contrast needs real layout, which jsdom lacks: checked in the browser instead. */
async function accessible() {
  const result = await axe.run(document.body, { rules: { "color-contrast": { enabled: false } } });
  expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join()}`)).toEqual([]);
}

function type(label: string, value: string) {
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
}

beforeEach(() => {
  forgetSession();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("signing in and out", () => {
  it("offers the sign-in and says it is not a certification", async () => {
    fakeCore({ "GET /me/memberships": ENDED });
    open("/");
    expect((await screen.findByRole("link", { name: "Sign in" })).getAttribute("href")).toBe("/api/v1/auth/login");
    expect(screen.getByText(/not a certification/i)).toBeTruthy();
    expect(screen.queryByText(/session has ended/i)).toBeNull();
    await accessible();
  });

  it("signs out through Core and shows the sign-in", async () => {
    const core = fakeCore({ ...LISTS, ...member("org_admin"), "POST /auth/logout": { status: 204 } });
    open("/organizations");
    fireEvent.click(await screen.findByRole("button", { name: "Sign out" }));
    await screen.findByRole("link", { name: "Sign in" });
    expect(core.posts("/auth/logout")[0]?.headers.get("X-CSRF-Token")).toBe("csrf-1");
    expect(screen.queryByText(/session has ended/i)).toBeNull();
  });

  it("does not pretend to be signed out when Core cannot be reached", async () => {
    fakeCore({ ...LISTS, ...member("org_admin"), "POST /auth/logout": "unreachable" });
    open("/organizations");
    fireEvent.click(await screen.findByRole("button", { name: "Sign out" }));
    expect((await screen.findByRole("alert")).textContent).toContain("cannot be reached");
    expect(screen.getByRole("button", { name: "Sign out" })).toBeTruthy();
  });

  it("reports a sign-out that failed for an unexpected reason", async () => {
    const core = fakeCore({ ...LISTS, ...member("org_admin") });
    open("/organizations");
    const button = await screen.findByRole("button", { name: "Sign out" });
    core.routes["GET /auth/csrf"] = "page";
    fireEvent.click(button);
    expect((await screen.findByRole("alert")).textContent).toContain("cannot be read");
  });

  it("shows what was created while the list was still loading", async () => {
    const core = fakeCore({
      ...LISTS,
      ...member("org_admin"),
      "GET /organizations": "never",
      "POST /organizations": { status: 201, json: { organizationId: "o", name: "Asia" } },
    });
    open("/organizations");
    const send = await screen.findByRole("button", { name: "Create organisation" });
    type("Name of the organisation", "Asia");
    core.routes["GET /organizations"] = { json: { items: [{ organizationId: "o", name: "Asia" }], nextCursor: null } };
    fireEvent.click(send);
    expect(await screen.findByRole("link", { name: "Asia" })).toBeTruthy();
  });

  it.each([false, true])(
    "sends nothing when another tab signed in to another company (already sent something: %s)",
    async (sentBefore) => {
      const created = { status: 201, json: { organizationId: "o", name: "Asia" } };
      const core = fakeCore({ ...LISTS, ...member("org_admin"), "POST /organizations": created });
      open("/organizations");
      const send = await screen.findByRole("button", { name: "Create organisation" });
      if (sentBefore) {
        type("Name of the organisation", "Asia");
        fireEvent.click(send);
        await waitFor(() => {
          expect(core.calls.filter((c) => c.method === "GET" && c.path === "/organizations")).toHaveLength(2);
        });
      }
      // The other session has another token: Core refuses the old one and accepts only the new one.
      core.routes["GET /me/memberships"] = SWITCHED;
      core.routes["GET /auth/csrf"] = { json: { token: "csrf-other" } };
      core.routes["POST /organizations"] = (call) =>
        call.headers.get("X-CSRF-Token") === "csrf-other"
          ? created
          : { status: 403, json: { title: "Forbidden", code: "CSRF_OR_ACCESS_DENIED" } };
      type("Name of the organisation", "Secret name");
      fireEvent.click(send);
      await title("You signed in differently in another tab");
      expect(core.posts("/organizations").filter((c) => c.headers.get("X-CSRF-Token") === "csrf-other")).toEqual([]);
      expect(screen.queryByText(/Sample company/)).toBeNull();
      await accessible();
    },
  );

  it("notices the other sign-in when the tab is shown again", async () => {
    const core = fakeCore({ ...LISTS, ...member("org_admin") });
    open("/organizations");
    await title("Organisations");
    // The page knows whose session it shows once it asks for something of its own.
    await waitFor(() => {
      expect(core.calls.some((c) => c.path === "/notifications/unread")).toBe(true);
    });
    core.routes["GET /me/memberships"] = SWITCHED;
    document.dispatchEvent(new Event("visibilitychange"));
    await title("You signed in differently in another tab");
  });

  it("says that a session has ended", async () => {
    const core = fakeCore({ ...LISTS, ...member("org_admin") });
    open("/organizations");
    const link = await screen.findByRole("link", { name: "Europe" });
    core.routes[`GET /assessments?organizationId=${ORG}`] = ENDED;
    fireEvent.click(link);
    await screen.findByText(/session has ended/i);
  });

  it("uses the active membership, not the first", async () => {
    fakeCore({ ...LISTS, ...member("readonly_auditor") });
    open("/organizations");
    await title("Organisations");
    expect(screen.getByText("Sample company, Read-only auditor")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Create organisation" })).toBeNull();
  });
});

describe("screens", () => {
  const screens: [string, string, string][] = [
    ["/organizations", "Organisations", "GET /organizations"],
    [`/organizations/${ORG}`, "Assessments", `GET /assessments?organizationId=${ORG}`],
    [`/organizations/${ORG}/products`, "Products and environments", `GET /organizations/${ORG}/products`],
    [`/organizations/${ORG}/assessments/new`, "New assessment", "GET /packs"],
    [`/organizations/${ORG}/assessments/a-1`, ASSESSMENT.name, "GET /assessments/a-1/coverage"],
    [`/organizations/${ORG}/assessments/a-1`, ASSESSMENT.name, "GET /assessments/a-1/progress"],
    [`/organizations/${ORG}/assessments/a-1/scope`, "Scope", "GET /assessments/a-1/scope-decisions"],
    [
      `/organizations/${ORG}/assessments/a-1/requirements`,
      "Requirements",
      "GET /assessments/a-1/requirements?limit=200",
    ],
    ["/reviews", "Reviews", "GET /reviews"],
    ["/passkeys", "My passkeys", "GET /me/webauthn/credentials"],
  ];

  it.each(screens)(
    "%s has no accessibility problems and takes the focus",
    async (path, heading) => {
      fakeCore({ ...LISTS, ...member("org_admin") });
      open(path);
      const h1 = await title(heading);
      await waitFor(() => {
        expect(screen.queryByText("Loading…")).toBeNull();
      });
      expect(document.activeElement).toBe(h1);
      expect(document.title).toContain(heading);
      await accessible();
    },
  );

  it.each(screens)("%s shows loading, a refusal, and an error with its reference", async (path, heading, call) => {
    const core = fakeCore({ ...LISTS, ...member("org_admin"), [call]: "never" });
    open(path);
    await title(heading);
    expect(await screen.findByText("Loading…")).toBeTruthy();
    cleanup();
    core.routes[call] = REFUSED;
    open(path);
    expect((await screen.findByRole("alert")).textContent).toContain("You are not allowed to do this.");
    cleanup();
    core.routes[call] = BROKEN;
    open(path);
    expect((await screen.findByRole("alert")).textContent).toContain("Reference: ref-5");
    core.routes[call] = (LISTS as Record<string, { json: unknown }>)[call] ?? BROKEN;
    fireEvent.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => {
      expect(screen.queryByRole("alert")).toBeNull();
    });
  });

  it("explains empty lists", async () => {
    const none = { json: { items: [], nextCursor: null } };
    fakeCore({
      ...member("org_admin"),
      "GET /organizations": none,
      [`GET /assessments?organizationId=${ORG}`]: none,
      [`GET /organizations/${ORG}/products`]: none,
      "GET /packs": { json: [] },
    });
    for (const [path, text] of [
      ["/organizations", /no organisations yet/],
      [`/organizations/${ORG}`, /no assessments for this organisation yet/],
      [`/organizations/${ORG}/products`, /no products yet/],
      [`/organizations/${ORG}/assessments/new`, /needs a product with an environment/],
    ] as const) {
      open(path);
      expect(await screen.findByText(text)).toBeTruthy();
      cleanup();
    }
  });

  it("loads further pages of a list", async () => {
    const core = fakeCore({
      ...member("org_admin"),
      "GET /organizations": { json: { items: [{ organizationId: "o-1", name: "First" }], nextCursor: "a b" } },
      "GET /organizations?cursor=a%20b": {
        json: { items: [{ organizationId: "o-2", name: "Second" }], nextCursor: null },
      },
    });
    open("/organizations");
    fireEvent.click(await screen.findByRole("button", { name: "Show more" }));
    await screen.findByRole("link", { name: "Second" });
    expect(screen.getByRole("link", { name: "First" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Show more" })).toBeNull();
    expect(core.calls.filter((c) => c.path.startsWith("/organizations"))).toHaveLength(2);
  });

  it("labels the coverage as internal readiness and warns about the pack", async () => {
    const core = fakeCore({ ...LISTS, ...member("readonly_auditor") });
    open(`/organizations/${ORG}/assessments/a-1`);
    expect(await screen.findByText("Internal readiness, not an official score.")).toBeTruthy();
    expect((await screen.findByText("Open gaps")).nextElementSibling?.textContent).toBe("2");
    expect(screen.getByText("Gap analysis")).toBeTruthy();
    expect(screen.queryByText(/signature check/)).toBeNull();
    expect(document.body.textContent).not.toMatch(/\bcertified\b|PCI compliant/i);
    cleanup();
    const packs = [{ ...ASSESSMENT.packs[0], advisory: true, integrityFailed: true }];
    core.routes["GET /assessments/a-1"] = { json: { ...ASSESSMENT, packs } };
    open(`/organizations/${ORG}/assessments/a-1`);
    expect(await screen.findByText(/signature check/)).toBeTruthy();
    expect(screen.getByText(/defect was reported/)).toBeTruthy();
  });

  it("says that an assessment out of reach does not exist, without a hint that it might", async () => {
    fakeCore({ ...LISTS, ...member("org_admin") });
    open(`/organizations/${ORG}/assessments/a-2`);
    await title("Assessment");
    expect(screen.getByRole("alert").textContent).toContain("This does not exist, or you have no access to it.");
    await accessible();
  });

  it("shows names as text, never as markup", async () => {
    const name = "<img src=x onerror=alert(1)>";
    fakeCore({ ...member("org_admin"), "GET /organizations": { json: { items: [{ organizationId: "o", name }] } } });
    open("/organizations");
    await screen.findByRole("link", { name });
    expect(document.querySelector("img")).toBeNull();
  });

  it("shows an unknown address as not found", async () => {
    fakeCore({ ...LISTS, ...member("org_admin") });
    open("/nowhere");
    await title("Page not found");
  });
});

describe("creating", () => {
  it("creates an assessment and opens it", async () => {
    const core = fakeCore({
      ...LISTS,
      ...member("compliance_manager"),
      "POST /assessments": { status: 201, json: ASSESSMENT },
    });
    open(`/organizations/${ORG}`);
    expect(await screen.findByText("/ Europe")).toBeTruthy();
    fireEvent.click(await screen.findByRole("link", { name: "New assessment" }));
    await screen.findByLabelText("Compliance pack");
    expect(screen.queryByText("Withdrawn standard")).toBeNull();
    type("Name of the assessment", " Yearly check ");
    type("Product", "p-1");
    await screen.findByRole("option", { name: "Live (Production)" });
    type("Environment", "e-1");
    type("Compliance pack", "sds-1");
    fireEvent.click(screen.getByRole("button", { name: "Create assessment" }));
    await title("Yearly check");
    const [sent] = core.posts("/assessments");
    expect(sent?.body).toEqual({ environmentId: "e-1", packIds: ["sds-1"], name: "Yearly check" });
    expect(sent?.headers.get("X-CSRF-Token")).toBe("csrf-1");
    expect(sent?.headers.get("Idempotency-Key")).toMatch(/^[0-9a-f-]{36}$/);
  });

  it("keeps the idempotency key when the same form is sent again, and only then", async () => {
    const core = fakeCore({ ...LISTS, ...member("org_admin"), "POST /organizations": "unreachable" });
    open("/organizations");
    const send = await screen.findByRole("button", { name: "Create organisation" });
    type("Name of the organisation", "Asia");
    fireEvent.click(send);
    await screen.findByRole("alert");
    fireEvent.click(send);
    await waitFor(() => {
      expect(core.posts("/organizations")).toHaveLength(2);
    });
    await screen.findByRole("alert");
    type("Name of the organisation", "Asia 2");
    core.routes["POST /organizations"] = { status: 201, json: { organizationId: "o", name: "Asia 2" } };
    fireEvent.click(send);
    await waitFor(() => {
      expect(core.posts("/organizations")).toHaveLength(3);
    });
    const [first, second, third] = core.posts("/organizations").map((c) => c.headers.get("Idempotency-Key"));
    expect(second).toBe(first);
    expect(third).not.toBe(first);
    await waitFor(() => {
      expect(core.calls.filter((c) => c.method === "GET" && c.path === "/organizations")).toHaveLength(2);
    });
  });

  it("fetches a new CSRF token once when the old one is refused", async () => {
    let token = 0;
    const core = fakeCore({
      ...LISTS,
      ...member("org_admin"),
      "GET /auth/csrf": () => ({ json: { token: `csrf-${String(++token)}` } }),
      "POST /organizations": (call) =>
        call.headers.get("X-CSRF-Token") === "csrf-2"
          ? { status: 201, json: { organizationId: "o", name: "Asia" } }
          : { status: 403, json: { title: "Forbidden", code: "CSRF_OR_ACCESS_DENIED" } },
    });
    open("/organizations");
    await screen.findByLabelText("Name of the organisation");
    type("Name of the organisation", "Asia");
    fireEvent.click(screen.getByRole("button", { name: "Create organisation" }));
    await waitFor(() => {
      expect(core.posts("/organizations")).toHaveLength(2);
    });
    const keys = core.posts("/organizations").map((c) => c.headers.get("Idempotency-Key"));
    expect(keys[0]).toBe(keys[1]);
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("adds an environment to a product", async () => {
    const core = fakeCore({
      ...LISTS,
      ...member("product_owner"),
      "POST /products/p-1/environments": { status: 201, json: { environmentId: "e-2", name: "Lab", kind: "test" } },
    });
    open(`/organizations/${ORG}/products`);
    fireEvent.click(await screen.findByRole("button", { name: "Add an environment to Checkout" }));
    expect(screen.queryByRole("button", { name: "Create product" })).toBeNull();
    const form = screen.getByRole("form", { name: "New environment for Checkout" });
    expect(document.activeElement).toBe(screen.getByLabelText("Name of the environment"));
    type("Name of the environment", "Lab");
    type("Kind", "test");
    await accessible();
    fireEvent.click(within(form).getByRole("button", { name: "Create environment" }));
    await waitFor(() => {
      expect(core.posts("/products/p-1/environments")[0]?.body).toEqual({ name: "Lab", kind: "test" });
    });
    const again = await screen.findByRole("button", { name: "Add an environment to Checkout" });
    expect(document.activeElement).toBe(again);
  });

  it("keeps the form and the keyboard's place while a list is loaded again", async () => {
    const path = `/organizations/${ORG}/products`;
    const product = { productId: "p-1", name: "Checkout" };
    const core = fakeCore({ ...LISTS, ...member("org_admin"), [`POST ${path}`]: { status: 201, json: product } });
    open(path);
    const field = await screen.findByLabelText("Name of the product");
    field.focus();
    core.routes[`GET ${path}`] = "never";
    type("Name of the product", "Checkout");
    fireEvent.click(screen.getByRole("button", { name: "Create product" }));
    await waitFor(() => {
      expect(core.calls.filter((c) => c.method === "GET" && c.path === path)).toHaveLength(2);
    });
    expect(document.activeElement).toBe(field);
    expect(screen.getByRole("heading", { name: "Checkout" })).toBeTruthy();
  });

  it("shows why Core refused a form", async () => {
    const taken = { status: 409, json: { title: "Conflict", detail: "A product with this name exists", code: "NAME_TAKEN" } };
    fakeCore({ ...LISTS, ...member("org_admin"), [`POST /organizations/${ORG}/products`]: taken });
    open(`/organizations/${ORG}/products`);
    await screen.findByLabelText("Name of the product");
    type("Name of the product", "Checkout");
    fireEvent.click(screen.getByRole("button", { name: "Create product" }));
    expect((await screen.findByRole("alert")).textContent).toContain("A product with this name exists");
  });
});
