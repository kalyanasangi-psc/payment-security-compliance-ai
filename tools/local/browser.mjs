// Uses the running local product in a real Chrome (`make local-check`): asks for evidence with the
// keyboard only, uploads it as the evidence contributor, and reads the result. Then takes the
// assessment through scope and applicability, with approvals by passkey. Also checks the
// screens with axe, colour contrast included. Uses the Chrome installed here; downloads nothing.
import { createRequire } from "node:module";

const require = createRequire(new URL("../../frontend/package.json", import.meta.url));
const { chromium } = require("playwright-core");
const axe = require("axe-core");
const PORTAL = "http://localhost:5173";

function expect(condition, what) {
  console.log(`${condition ? "ok   " : "FAIL "} browser: ${what}`);
  if (!condition) throw new Error(what);
}

/** A person in a browser profile of their own, signed in through the sample sign-in page. */
async function signIn(browser, idp, name) {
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

async function accessible(page, screen) {
  await page.evaluate(axe.source);
  const { violations } = await page.evaluate(() => globalThis.axe.run(document));
  expect(violations.length === 0, `${screen}: no accessibility problem ${violations.map((v) => `${v.id} ${v.nodes[0].html}`).join("; ")}`);
}

/** Presses Tab until the element has the focus, as somebody without a mouse does. */
async function reach(page, locator) {
  await locator.waitFor();
  for (let i = 0; i < 60; i++) {
    if (await locator.evaluate((e) => e === document.activeElement)) return;
    await page.keyboard.press("Tab");
  }
  throw new Error(`the keyboard does not reach ${locator}`);
}

async function press(page, locator, key = "Enter") {
  await reach(page, locator);
  await page.keyboard.press(key);
}

const link = (page, name) => page.getByRole("link", { name, exact: true });
const button = (page, name) => page.getByRole("button", { name, exact: true });

async function openAssessment(page) {
  await link(page, "Blue River Europe").click();
  await link(page, "Check sds-1").click();
  await page.getByRole("heading", { level: 1, name: "Check sds-1" }).waitFor();
}

/** Adds a passkey of Chrome's virtual security key, as a fingerprint reader would answer. */
async function addPasskey(page) {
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
async function approve(page, name) {
  await press(page, link(page, "Reviews"));
  await press(page, page.getByRole("link", { name }));
  await reach(page, page.getByRole("radio", { name: "Approve" }));
  await page.keyboard.press("Space");
  await accessible(page, `review: ${name}`);
  await press(page, button(page, "Confirm with your passkey"));
  await page.getByText("Your decision was saved.").waitFor();
}

/** Moves the assessment on and waits until the overview shows the new state. */
async function moveTo(page, state) {
  await link(page, "Overview").click();
  await button(page, `Continue with: ${state}`).click();
  await page.locator("dl").first().getByText(state, { exact: true }).waitFor();
}

async function decideComponent(page, component, kind, decision, reason) {
  await page.getByLabel("Component", { exact: true }).fill(component);
  await page.getByLabel("Kind").selectOption({ label: kind });
  await page.getByLabel("Decision", { exact: true }).selectOption({ label: decision });
  await page.getByLabel("Reason").fill(reason);
  await button(page, "Save").click();
  await page.getByRole("rowheader", { name: component }).waitFor();
}

/** From the new assessment to applicability; every approval is given by a second person. */
async function assessmentWork(browser, manager) {
  await link(manager, "Compliance AI Platform").click();
  await openAssessment(manager);
  await accessible(manager, "overview");
  await moveTo(manager, "Discovery");
  await moveTo(manager, "Profile confirmation");
  const owner = await signIn(browser, "blue-river", "owner");
  await addPasskey(owner);
  await accessible(owner, "my passkeys");
  await approve(owner, /Profile confirmation/);
  expect(true, "the product owner confirms the profile with a passkey");

  await manager.reload();
  await moveTo(manager, "Scoping");
  await link(manager, "Scope").click();
  await decideComponent(manager, "payment-api", "Cardholder data environment", "In scope", "It stores the data");
  await decideComponent(manager, "marketing-site", "Probably out of scope", "Out of scope", "No data and no way to it");
  await manager.getByText("Waiting for approval").waitFor();
  await accessible(manager, "scope");
  await moveTo(manager, "Scope review");
  await manager.getByRole("heading", { name: /^Missing for/ }).first().waitFor();
  const assessor = await signIn(browser, "blue-river", "assessor");
  await addPasskey(assessor);
  await approve(assessor, /marketing-site/);
  expect(true, "an assessor approves the exclusion");

  await manager.reload();
  await moveTo(manager, "Applicability");
  await link(manager, "Requirements").click();
  await accessible(manager, "requirements");
  await manager.getByRole("link", { name: /SDS-1\.1/ }).click();
  await manager.getByLabel("Applicability").selectOption({ label: "Not applicable" });
  await manager.getByLabel("Reason").fill("The sample stores no data");
  await accessible(manager, "requirement");
  await button(manager, "Save").click();
  await manager.getByText("Saved: Not applicable, waiting for approval.").waitFor();
  await approve(assessor, /SDS-1\.1/);
  await manager.reload();
  await manager.getByText("“Not applicable” is approved.").waitFor();
  expect(true, "and that a requirement does not apply");
  return [owner, assessor];
}

const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  // The first sign-in turns the invitation into a membership, so that the person can be asked.
  const contributor = await signIn(browser, "blue-river", "contributor");
  const manager = await signIn(browser, "blue-river", "manager");

  await press(manager, link(manager, "Blue River Europe"));
  await press(manager, link(manager, "Check sds-1"));
  await press(manager, link(manager, "Evidence requests"));
  await press(manager, link(manager, "Ask for evidence"));
  await reach(manager, manager.getByLabel("Evidence", { exact: true }));
  await manager.keyboard.type("Annual key");
  await reach(manager, manager.getByLabel("Owner"));
  await manager.keyboard.type("contributor");
  await reach(manager, manager.getByLabel("Due date"));
  const due = new Date(Date.now() + 20 * 86_400_000).toISOString().slice(0, 10).split("-");
  await manager.keyboard.type(`${due[2]}${due[1]}${due[0]}`);
  await accessible(manager, "ask for evidence");
  await press(manager, button(manager, "Ask"));
  const row = (page) => page.getByRole("row", { name: /Annual key review record/ });
  await row(manager).waitFor();
  expect((await row(manager).innerText()).includes("contributor@blue-river.example.test"), "asked with the keyboard only");
  await accessible(manager, "requests");

  await openAssessment(contributor);
  await link(contributor, "Evidence requests").click();
  await row(contributor).waitFor();
  expect((await contributor.getByRole("row").count()) === 2, "the contributor sees the one request made to them");
  await link(contributor, "Upload for Annual key review record").click();
  await contributor.getByLabel("File").setInputFiles({
    name: "key-review.csv",
    mimeType: "text/csv",
    buffer: Buffer.from("key,reviewed\nsample,yes\n"),
  });
  await accessible(contributor, "upload");
  await button(contributor, "Upload").click();
  const record = link(contributor, "key-review.csv");
  await record.waitFor({ timeout: 60_000 }); // a link once the file is accepted; the list refreshes itself
  expect((await contributor.locator("tbody tr").count()) === 1, "and their own upload only");
  await accessible(contributor, "evidence");
  await record.click();
  await contributor.getByRole("heading", { level: 1, name: "Evidence record" }).waitFor();
  await accessible(contributor, "evidence record");

  await manager.reload();
  await row(manager).waitFor();
  expect((await row(manager).innerText()).includes("Partially collected"), "the manager sees that something arrived");
  await button(manager, "Change Annual key review record").click();
  await manager.getByLabel("State").selectOption({ label: "Collected" });
  await accessible(manager, "change a request");
  await button(manager, "Save").click();
  await row(manager).filter({ hasText: /Collected/ }).filter({ hasNotText: "Partially" }).waitFor();
  expect(true, "and closes the request");
  await manager.setViewportSize({ width: 320, height: 700 });
  const overflow = await manager.evaluate(() => document.documentElement.scrollWidth > innerWidth);
  expect(!overflow, "the list fits a narrow window");

  await manager.setViewportSize({ width: 1100, height: 800 });
  const requests = manager.url();
  const approvers = await assessmentWork(browser, manager);

  const other = await signIn(browser, "cedar", "admin");
  await other.goto(manager.url());
  await other.getByRole("alert").waitFor();
  expect((await other.getByText("Encrypt demo data").count()) === 0, "company 2 sees no requirement at the same address");
  await other.goto(requests);
  await other.getByRole("alert").waitFor();
  expect((await other.getByText("Annual key").count()) === 0, "company 2 sees nothing at the same address");
  const problems = [contributor, manager, ...approvers].flatMap((page) => page.problems);
  expect(problems.length === 0, `no error in the browser's console ${problems.join("; ")}`);
} finally {
  await browser.close();
}
