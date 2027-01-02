// What a person does in the portal, for the browser check and the guided demonstration: signing in,
// working with the keyboard, approving with a passkey, and checking a screen with axe.
import { createRequire } from "node:module";

const require = createRequire(new URL("../../frontend/package.json", import.meta.url));
export const { chromium } = require("playwright-core");
const axe = require("axe-core");
export const PORTAL = "http://localhost:5173";

export function expect(condition, what) {
  console.log(`${condition ? "ok   " : "FAIL "} browser: ${what}`);
  if (!condition) throw new Error(what);
}

/** A person in a browser profile of their own, signed in through the sample sign-in page. */
export async function signIn(browser, idp, name) {
  const context = await browser.newContext({ viewport: { width: 1100, height: 800 }, locale: "en-GB" });
  const page = await context.newPage();
  page.setDefaultTimeout(15_000);
  page.problems = [];
  page.on("console", (m) => {
    // The portal finds out by a 401 that nobody is signed in yet.
    if (m.type() === "error" && !m.text().includes("401")) page.problems.push(`${m.text()} ${m.location().url}`);
  });
  page.on("pageerror", (e) => page.problems.push(String(e)));
  await page.goto(PORTAL);
  await page.getByRole("link", { name: /sign in/i }).or(page.getByRole("button", { name: /sign in/i })).first().click();
  await page.locator(`button[data-idp="${idp}"][data-name="${name}"]`).click();
  await page.getByRole("heading", { level: 1, name: "Organisations" }).waitFor();
  return page;
}

export async function accessible(page, screen) {
  await page.evaluate(axe.source);
  const { violations } = await page.evaluate(() => globalThis.axe.run(document));
  expect(violations.length === 0, `${screen}: no accessibility problem ${violations.map((v) => `${v.id} ${v.nodes[0].html}`).join("; ")}`);
}

/** Presses Tab until the element has the focus, as somebody without a mouse does. */
export async function reach(page, locator) {
  await locator.waitFor();
  for (let i = 0; i < 60; i++) {
    if (await locator.evaluate((e) => e === document.activeElement)) return;
    await page.keyboard.press("Tab");
  }
  throw new Error(`the keyboard does not reach ${locator}`);
}

export async function press(page, locator, key = "Enter") {
  await reach(page, locator);
  await page.keyboard.press(key);
}

/** Chooses an option by typing its name. */
export async function choose(page, select, name) {
  await reach(page, select);
  await page.keyboard.type(name);
  const chosen = await select.evaluate((e) => e.selectedOptions[0]?.text);
  if (chosen !== name) throw new Error(`the keyboard chose ${chosen} instead of ${name}`);
}

/** Types a date, in days from today, as the date field of an English browser takes it. */
export async function type(page, field, days) {
  const [year, month, day] = new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10).split("-");
  await reach(page, field);
  await page.keyboard.type(`${day}${month}${year}`);
}

export const link = (page, name) => page.getByRole("link", { name, exact: true });
export const button = (page, name) => page.getByRole("button", { name, exact: true });

export async function openAssessment(page, name = "Check sds-1", organization = "Blue River Europe") {
  await link(page, "Compliance AI Platform").click();
  await link(page, organization).click();
  await link(page, name).click();
  await page.getByRole("heading", { level: 1, name }).waitFor();
}

/** Adds a passkey of Chrome's virtual security key, as a fingerprint reader would answer. */
export async function addPasskey(page) {
  const session = await page.context().newCDPSession(page);
  await session.send("WebAuthn.enable");
  await session.send("WebAuthn.addVirtualAuthenticator", {
    options: { protocol: "ctap2", transport: "internal", hasResidentKey: true, hasUserVerification: true, isUserVerified: true },
  });
  await link(page, "My passkeys").click();
  await page.getByLabel("Name, for example “Work laptop”").fill("Sample key");
  await button(page, "Add a passkey").click();
  await page.getByText("The passkey was added.").waitFor();
  await page.getByRole("rowheader", { name: "Sample key" }).waitFor();
}

/** Approves the review that waits for this person, with the passkey and without a mouse. */
export async function approve(page, name) {
  await press(page, link(page, "Reviews"));
  await press(page, page.getByRole("link", { name }));
  await reach(page, page.getByRole("radio", { name: "Approve" }));
  await page.keyboard.press("Space");
  await accessible(page, `review: ${name}`);
  await press(page, button(page, "Confirm with your passkey"));
  await page.getByText("Your decision was saved.").waitFor();
}

/** Moves the assessment on and waits until the overview shows the new state. */
export async function moveTo(page, state) {
  await link(page, "Overview").click();
  await button(page, `Continue with: ${state}`).click();
  await page.locator("dl").first().getByText(state, { exact: true }).waitFor();
}
