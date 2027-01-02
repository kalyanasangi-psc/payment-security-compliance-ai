// Uses the running local product in a real Chrome (`make local-check`): asks for evidence with the
// keyboard only, uploads it as the evidence contributor, and reads the result. Then takes the
// assessment through scope and applicability, with approvals by passkey. Also checks the
// screens with axe, colour contrast included. Uses the Chrome installed here; downloads nothing.
import { execFileSync } from "node:child_process";
import { readdir, readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { homedir } from "node:os";
import { join } from "node:path";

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

/** Chooses an option by typing its name. */
async function choose(page, select, name) {
  await reach(page, select);
  await page.keyboard.type(name);
  const chosen = await select.evaluate((e) => e.selectedOptions[0]?.text);
  if (chosen !== name) throw new Error(`the keyboard chose ${chosen} instead of ${name}`);
}

/** Types a date, in days from today, as the date field of an English browser takes it. */
async function type(page, field, days) {
  const [year, month, day] = new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10).split("-");
  await reach(page, field);
  await page.keyboard.type(`${day}${month}${year}`);
}

const link = (page, name) => page.getByRole("link", { name, exact: true });
const button = (page, name) => page.getByRole("button", { name, exact: true });

async function openAssessment(page, name = "Check sds-1") {
  await link(page, "Compliance AI Platform").click();
  await link(page, "Blue River Europe").click();
  await link(page, name).click();
  await page.getByRole("heading", { level: 1, name }).waitFor();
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
  await page.getByLabel("Decision", { exact: true }).selectOption({ label: decision });
  await page.getByLabel("Kind").selectOption({ label: kind });
  await page.getByLabel("Reason").fill(reason);
  await button(page, "Save").click();
  await page.getByRole("rowheader", { name: component }).waitFor();
}

/** What the simulated AI reads as parts of the architecture. */
const SYSTEMS = [
  "The api is called payment-api",
  "The application is called marketing-site",
  "marketing-site communicates with payment-api",
  "Personal data flows from marketing-site to payment-api",
];

/** The person describes the environment, the simulated AI notes it, and the person confirms each note. */
async function describes(manager) {
  await press(manager, link(manager, "Facts"));
  await reach(manager, manager.getByLabel("Your message"));
  for (const line of ["Manages keys: yes", "Changes software: yes", "Public website: yes", "payment-api stores demo data: yes", "marketing-site stores demo data: no", ...SYSTEMS]) {
    await manager.keyboard.type(line);
    await manager.keyboard.press("Enter");
  }
  await press(manager, button(manager, "Send"));
  const component = "Does this component store demo data?";
  const notes = [
    "Yes: Does your team manage encryption keys in this environment?",
    "Yes: Does your team change the software of this environment?",
    "Yes: Does this environment have a public website?",
    `Yes: ${component} (payment-api)`,
    `No: ${component} (marketing-site)`,
  ];
  await button(manager, notes[4]).waitFor({ timeout: 60_000 });
  const chat = manager.getByRole("list", { name: "Messages" });
  await chat.getByText("Does this environment store demo data?").waitFor({ timeout: 60_000 });
  await accessible(manager, "facts and chat");
  expect((await manager.getByText("The AI read this. Please check it").count()) === 5, "the AI notes five answers from the chat and asks for the missing one");
  for (const note of notes) {
    await press(manager, button(manager, note));
    await button(manager, note).waitFor({ state: "detached" });
  }
  expect((await manager.getByText(/^Confirmed: /).count()) === 5, "and the manager confirms them with the keyboard only");
}

async function openArchitecture(page) {
  await link(page, "Compliance AI Platform").click();
  await link(page, "Blue River Europe").click();
  await press(page, link(page, "Products and environments"));
  await press(page, page.getByRole("link", { name: "Architecture of Production" }).first());
  await page.getByRole("heading", { level: 1, name: "Architecture" }).waitFor();
}

/** The AI's reading counts only once it is confirmed; a correction makes a new version. */
async function drawn(manager) {
  await openArchitecture(manager);
  await manager.getByText("Read by the AI (4)").waitFor();
  await manager.getByRole("heading", { name: "Version 1: Not confirmed yet" }).waitFor();
  await accessible(manager, "architecture read by the AI");
  await press(manager, button(manager, "Add a component"));
  await manager.getByLabel("Name", { exact: true }).waitFor();
  await manager.keyboard.type("office-network");
  await choose(manager, manager.getByLabel("Kind of component"), "Network component");
  await press(manager, button(manager, "Take over"));
  await press(manager, button(manager, "Save as a new version"));
  await manager.getByRole("heading", { name: "Version 2: Not confirmed yet" }).waitFor();
  await press(manager, manager.getByText("What changed since version 1"));
  await manager.getByText("Components concerned: office-network").waitFor();
  await press(manager, button(manager, "Confirm this version"));
  await manager.getByRole("heading", { name: "Version 2: Confirmed" }).waitFor();
  await accessible(manager, "confirmed architecture");
  for (const [name, start] of [["SVG", "<svg"], ["PNG", "\x89PNG"], ["Mermaid", "flowchart"]]) {
    const arrives = manager.waitForEvent("download");
    await press(manager, button(manager, `Save as ${name}`));
    const bytes = await readFile(await (await arrives).path());
    expect(bytes.toString("latin1").includes(start), `the diagram is saved as ${name}`);
  }
  expect(true, "what the AI read of the systems is corrected and confirmed by a person, with the keyboard only");
}

/** A later change stops the assessment until the decisions it concerns are confirmed again. */
async function changes(manager, assessor) {
  await openArchitecture(manager);
  await press(manager, button(manager, "Change marketing-site"));
  await manager.getByLabel("Its version, if known").fill("2.0");
  await press(manager, button(manager, "Take over"));
  await press(manager, button(manager, "Save as a new version"));
  await manager.getByRole("heading", { name: "Version 3: Not confirmed yet" }).waitFor();
  await press(manager, button(manager, "Confirm this version"));
  await manager.getByRole("heading", { name: "Version 3: Confirmed" }).waitFor();
  await openAssessment(manager);
  await press(manager, link(manager, "Scope"));
  const changed = manager.getByRole("region", { name: "Something changed" });
  await changed.waitFor();
  expect((await changed.innerText()).includes("marketing-site"), "a change of the architecture names the scope decision it concerns");
  await accessible(manager, "changed architecture");
  await press(manager, button(manager, "Take the change over"));
  await manager.getByText("This assessment rests on version 3 of the architecture.").waitFor();
  await link(manager, "Overview").click();
  await manager.getByRole("heading", { name: /^Missing for/ }).first().waitFor();
  await approve(assessor, /marketing-site/);
  expect(true, "and the assessment goes on only after that decision is confirmed again");
}

/** Who reads what where: the plan per requirement and testing procedure, and a named owner. */
async function planned(manager) {
  await openAssessment(manager);
  await press(manager, link(manager, "Evidence plan"));
  const entries = manager.getByRole("list", { name: "Entries of the plan" });
  await entries.waitFor();
  const text = await entries.innerText();
  expect(["SDS-1.2", "SDS-2.1", "SDS-2.2", "SDS-2.3"].every((r) => text.includes(r)), "the plan lists every requirement that applies");
  expect(!text.includes("SDS-1.1"), "and not the one that does not apply");
  await press(manager, entries.getByRole("button", { name: /^Name owner or component of SDS-1\.2/ }).first());
  await choose(manager, manager.getByLabel("Owner", { exact: true }), "contributor@blue-river.example.test");
  await press(manager, button(manager, "Save"));
  await entries.getByText(/Owner: contributor@/).first().waitFor();
  await entries.getByText(/^All attributes/).first().click();
  await accessible(manager, "evidence plan");
  expect(true, "and names the person who brings the evidence");
}

/** An interview is recorded by an assessor and counted; a draft counts for nothing. */
async function askedAndDrafted(manager, assessor) {
  await openAssessment(assessor);
  await press(assessor, link(assessor, "Interviews"));
  await choose(assessor, assessor.getByLabel("What it was"), "Interview");
  await type(assessor, assessor.getByLabel("Date", { exact: true }), 0);
  await assessor.getByLabel("Role of the person spoken to").fill("Key custodian");
  await assessor.getByLabel("What was said or seen", { exact: true }).fill("The keys are reviewed every year in March.");
  await choose(assessor, assessor.getByLabel("Requirement", { exact: true }), "SDS-1.2");
  await press(assessor, assessor.getByLabel("SDS-1.2.a"), "Space");
  await accessible(assessor, "record an interview");
  await press(assessor, button(assessor, "Save the record"));
  await assessor.getByText("The record is saved.").waitFor();
  await accessible(assessor, "interviews");

  await openAssessment(manager);
  const count = async (name) => {
    const pair = manager.locator("dl .pair").filter({ has: manager.getByText(name, { exact: true }) });
    await pair.waitFor();
    return (await pair.locator("dd").innerText()).trim();
  };
  expect((await count("Interviews held")) === "1", "an interview is recorded and counted");
  const collected = await count("Evidence collected");
  await press(manager, link(manager, "Drafts"));
  await press(manager, link(manager, "Write a draft"));
  await choose(manager, manager.getByLabel("Kind of document"), "Policy");
  await manager.getByLabel("Title", { exact: true }).fill("Key policy");
  await press(manager, button(manager, "Start from what is recorded"));
  await manager.waitForFunction(() => document.querySelector("textarea")?.value.includes("To be completed"));
  await press(manager, button(manager, "Save the draft"));
  await manager.getByRole("heading", { level: 1, name: "Key policy" }).waitFor();
  await accessible(manager, "draft");
  await openAssessment(manager);
  expect((await count("Evidence collected")) === collected, "a draft is marked as one and counts for nothing");
}

/** The rules decide on the confirmed answers, the AI writes the reasons. */
async function proposes(manager) {
  await press(manager, link(manager, "Facts"));
  await press(manager, button(manager, "Let the AI propose scope and applicability"));
  await manager.getByText("The AI has started.").waitFor();
  await press(manager, link(manager, "Scope"));
  const row = manager.getByRole("row", { name: /^marketing-site/ });
  const other = manager.getByRole("row", { name: /^payment-api/ });
  // One is written after the other.
  for (let i = 0; i < 30 && ((await row.count()) === 0 || (await other.count()) === 0); i++) {
    await manager.waitForTimeout(1000);
    await manager.reload();
    await manager.getByRole("form", { name: "Decide on a component" }).waitFor();
  }
  const [inside, outside] = [await other.innerText(), await row.innerText()];
  expect(inside.includes("In scope") && inside.includes("Written by the AI"), "the AI proposes a component in scope");
  expect(outside.includes("Waiting for approval"), "and an exclusion, which waits for a person");
  await press(manager, button(manager, "Confirm that payment-api is in scope"));
  await manager.getByText("You confirmed that “payment-api” is in scope.").waitFor();
  expect(true, "a person confirms the component the AI put in scope");
}

/** From the new assessment to applicability; every approval is given by a second person. */
async function assessmentWork(browser, manager, contributor) {
  await openAssessment(manager);
  await accessible(manager, "overview");
  await moveTo(manager, "Discovery");
  await describes(manager);
  await drawn(manager);
  await openAssessment(manager);
  await moveTo(manager, "Profile confirmation");
  const owner = await signIn(browser, "blue-river", "owner");
  await addPasskey(owner);
  await accessible(owner, "my passkeys");
  await approve(owner, /Profile confirmation/);
  expect(true, "the product owner confirms the profile with a passkey");

  await manager.reload();
  await moveTo(manager, "Scoping");
  await proposes(manager);
  await decideComponent(manager, "office-network", "Needs investigation", "In scope", "It reaches the data");
  // Nobody can approve an exclusion without evidence.
  await press(manager, button(manager, "Attach evidence to marketing-site"));
  await press(manager, manager.getByLabel("key-review.csv"), "Space");
  await press(manager, button(manager, "Attach"));
  await manager.getByText("Attached to “marketing-site”.").waitFor();
  await accessible(manager, "scope");
  await moveTo(manager, "Scope review");
  await manager.getByRole("heading", { name: /^Missing for/ }).first().waitFor();
  const assessor = await signIn(browser, "blue-river", "assessor");
  await addPasskey(assessor);
  await approve(assessor, /marketing-site/);
  expect(true, "an assessor approves the exclusion");
  await changes(manager, assessor);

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
  const { second, third, collector, report, testers } = await concluded(browser, manager, assessor, contributor);
  return { approvers: [owner, assessor, third, second], collector, report, testers };
}

async function uploadFile(page, name, text) {
  await page.getByLabel("File").setInputFiles({ name, mimeType: "text/csv", buffer: Buffer.from(text) });
}

/** From the gap to the accepted repair; planned, reported and accepted with the keyboard only. */
async function repaired(manager, contributor, second, readProof) {
  await openAssessment(manager);
  await press(manager, link(manager, "Gaps"));
  await manager.getByRole("heading", { name: "Potential weakness (1)" }).waitFor();
  await accessible(manager, "gaps");
  await press(manager, link(manager, "Plan a measure for SDS-1.2"));
  const write = async (name, text) => {
    await reach(manager, manager.getByLabel(name));
    await manager.keyboard.type(text);
  };
  await write("What is to be done", "Review every key and record it");
  await write("What can happen if it is not done", "Old keys stay in use");
  await write("Affected components, one per line", "payment-api");
  await choose(manager, manager.getByLabel("Priority"), "High");
  await choose(manager, manager.getByLabel("Responsible person"), "contributor@blue-river.example.test");
  await type(manager, manager.getByLabel("Due date"), 10);
  await accessible(manager, "plan a measure");
  await press(manager, button(manager, "Save the measure"));
  await manager.getByRole("heading", { level: 1, name: "Measure for SDS-1.2" }).waitFor();
  await accessible(manager, "measure");
  expect(true, "the manager plans a measure for the gap with the keyboard only");

  await openAssessment(contributor);
  await link(contributor, "Gaps").click();
  await link(contributor, "SDS-1.2").click();
  const measure = contributor.url();
  await link(contributor, "Upload proof").click();
  await uploadFile(contributor, "key-review-2.csv", "key,reviewed\nsample,yes\nsecond,yes\n");
  await button(contributor, "Upload").click();
  await link(contributor, "key-review-2.csv").waitFor({ timeout: 60_000 });
  await contributor.goto(measure);
  await press(contributor, contributor.getByLabel("key-review-2.csv"), "Space");
  await accessible(contributor, "report a repair");
  await press(contributor, button(contributor, "Report as done"));
  await contributor.getByText(/Reported\. Somebody who had no part/).waitFor();
  expect(true, "the responsible person proves and reports the repair");

  await readProof();
  await approve(second, /SDS-1\.2/);
  await contributor.reload();
  await contributor.getByText("Repair accepted").waitFor();
  await accessible(contributor, "closed measure");
  expect(true, "somebody who had no part in it accepts the repair");
}

/** A gap assessment is created, reviewed by a second person and downloaded, with the keyboard only. */
async function reported(manager, second) {
  await openAssessment(manager);
  await press(manager, link(manager, "Reports"));
  await choose(manager, manager.getByLabel("Kind of report"), "Gap assessment: results of all requirements, gaps and evidence");
  await accessible(manager, "reports");
  await press(manager, button(manager, "Create report"));
  await manager.getByRole("heading", { level: 1, name: "Gap assessment" }).waitFor();
  expect((await manager.getByText("Waiting for acceptance").count()) > 0, "the report shows results nobody accepted as waiting");
  await press(manager, button(manager, "Ask for a review"));
  await manager.getByText("The review was asked for.").waitFor();
  await approve(second, /Review of a report/);
  await manager.reload();
  await manager.getByText("Customer-reviewed report.").waitFor();
  await accessible(manager, "report");
  for (const [name, start] of [["PDF", "%PDF-"], ["Excel", "PK"], ["JSON", "{"]]) {
    const arrives = manager.waitForEvent("download");
    await press(manager, link(manager, `Download ${name}`));
    const file = await arrives;
    const bytes = await readFile(await file.path());
    expect(bytes.subarray(0, start.length).toString() === start, `and is downloaded as ${name}`);
    if (process.env.PSC_KEEP_REPORTS) await file.saveAs(join(process.env.PSC_KEEP_REPORTS, file.suggestedFilename()));
  }
  return manager.url();
}

/** The simulated AI reads the evidence and gives a second opinion; started without a mouse. */
async function aiHelps(manager) {
  await openAssessment(manager);
  await press(manager, link(manager, "AI help"));
  await press(manager, button(manager, "Let the AI read the evidence"));
  await manager.getByText(/suggestions? waits? for a person/).waitFor({ timeout: 60_000 });
  await accessible(manager, "AI help");
  expect((await manager.getByText("$0.00").count()) > 0, "the AI reads the evidence and shows its cost");
  await press(manager, link(manager, "Requirements"));
  await press(manager, manager.getByRole("link", { name: /SDS-1\.2/ }));
  await press(manager, button(manager, "Ask the AI for a second opinion"));
  await manager.getByText("The AI has started.").waitFor();
  const second = manager.getByRole("heading", { name: "Second opinion" });
  for (let i = 0; i < 30 && (await second.count()) === 0; i++) {
    await manager.waitForTimeout(1000);
    await manager.reload();
    await manager.getByRole("region", { name: "What the AI says" }).waitFor();
  }
  expect((await second.count()) === 1, "and gives a second opinion with its passages");
  const steps = await manager.getByRole("region", { name: "How the result came about" }).innerText();
  expect(steps.includes("The AI’s second opinion") && steps.includes("Result now"), "and one place shows how the result came about");
  await accessible(manager, "how the result came about");
}

/** The manager lets the AI lead the last step: it writes its texts, Core makes the draft and waits for a person. */
async function ledToTheDraft(manager) {
  await openAssessment(manager);
  await press(manager, link(manager, "AI help"));
  const lead = manager.getByRole("region", { name: "Let the AI lead" });
  await lead.getByText("Off.").waitFor();
  await press(manager, button(manager, "Switch on"));
  await lead.getByText(/The last decision is made by a person/).waitFor({ timeout: 90_000 });
  await accessible(manager, "the AI leads");
  expect((await lead.getByText("All together").count()) === 1, "the AI leads to the final review and waits for a person; every requirement is counted");
  await press(manager, button(manager, "Switch off"));
  await lead.getByText("Off.").waitFor();
  await press(manager, link(manager, "Reports"));
  await press(manager, link(manager, "Gap assessment"));
  const written = manager.getByRole("region", { name: "Written by an AI" });
  await written.waitFor();
  expect((await written.innerText()).length > 100, "the draft was made by itself, with the texts of the AI marked as such");
  await accessible(manager, "draft with texts of the AI");
}

/** The manager asks the contributor for one kind of evidence. */
async function asksFor(manager, evidence) {
  await openAssessment(manager);
  await link(manager, "Evidence requests").click();
  await link(manager, "Ask for evidence").click();
  const chosen = await manager.getByLabel("Evidence", { exact: true }).locator("option", { hasText: evidence }).getAttribute("value");
  await manager.getByLabel("Evidence", { exact: true }).selectOption(chosen);
  const owner = await manager.getByLabel("Owner").locator("option", { hasText: "contributor@" }).getAttribute("value");
  await manager.getByLabel("Owner").selectOption(owner);
  await type(manager, manager.getByLabel("Due date"), 20);
  await button(manager, "Ask").click();
  await manager.getByRole("row", { name: new RegExp(evidence) }).waitFor();
}

/** From the evidence to the completion: read, answered, judged, accepted by a second person. */
async function concluded(browser, manager, assessor, contributor) {
  const requirement = async (page, id) => {
    await link(page, "Requirements").click();
    await page.getByRole("link", { name: id }).click();
  };
  const judge = async (page, form, field, value, cites) => {
    const panel = page.getByRole("form", { name: form });
    await choose(page, panel.getByLabel(field), value);
    if (cites) await press(page, panel.getByLabel(cites), "Space");
    await reach(page, panel.getByLabel("Reason"));
    await page.keyboard.type("Checked against the file");
    await press(page, panel.getByRole("button", { name: "Save" }));
    await page.getByText(`Saved: ${value}.`).waitFor();
    // The new state is loaded after that, and empties the forms.
    const state = page.locator("dl .pair").filter({ has: page.getByText(field, { exact: true }) });
    await state.getByText(value, { exact: true }).waitFor();
  };
  await link(manager, "Requirements").click();
  const applies = await manager.getByRole("row", { name: /SDS-1\.2/ }).innerText();
  expect(applies.includes("Applicable"), "SDS-1.2 applies, from the confirmed answer");
  await openAssessment(manager);
  await moveTo(manager, "Planning");
  await planned(manager);
  await openAssessment(manager);
  await moveTo(manager, "Collection");
  await askedAndDrafted(manager, assessor);
  // With a needed test the way leads over its permission and its result.
  const second = await signIn(browser, "blue-river", "assessor2");
  await addPasskey(second);
  const collector = await signIn(browser, "blue-river", "admin");
  await addPasskey(collector);
  const testers = await permitted(browser, manager, collector);
  await openAssessment(manager);
  for (const state of ["Testing authorization", "Pending test results"]) await moveTo(manager, state);
  await ran(manager);
  await openAssessment(manager);
  // Nobody has asked for the evidence of these two yet; the page says so by name.
  await manager.getByText(/^2 requirement\(s\) without requested or received evidence: SDS-2\.1, SDS-2\.2\./).waitFor();
  await asksFor(manager, "Security checks in the build");
  // The evidence of the other one can only be read from GitHub, which is connected later.
  await openAssessment(assessor);
  await requirement(assessor, /SDS-2\.1/);
  await judge(assessor, "Is the evidence sufficient?", "Evidence check", "Missing");
  expect(true, "the validation waits until evidence was asked for or recorded as missing for every requirement");
  await openAssessment(manager);
  await moveTo(manager, "Validation");

  await aiHelps(manager);

  await openAssessment(assessor);
  await requirement(assessor, /SDS-1\.2/);
  // From here to the measure without a mouse.
  const answer = async (file, value, suggested) => {
    await press(assessor, link(assessor, file));
    const text = assessor.getByRole("region", { name: "Text of the file" });
    await text.waitFor();
    const shown = await text.innerText();
    await reach(assessor, text);
    if (suggested) {
      const panel = assessor.getByRole("region", { name: /^Suggestion of the AI/ });
      expect((await panel.innerText()).includes(suggested), "the AI's suggestion stands beside its passage");
      await press(assessor, panel.getByRole("button", { name: "Take over" }));
      await assessor.getByText(/The answers are filled in/).waitFor();
    }
    await choose(assessor, assessor.getByLabel("Were all encryption keys reviewed?", { exact: true }), value);
    await type(assessor, assessor.getByLabel("Date the evidence is from", { exact: true }), 0);
    await press(assessor, assessor.getByLabel("I read the document"), "Space");
    await accessible(assessor, `evidence text, ${file}`);
    await press(assessor, button(assessor, "Save the answers"));
    await assessor.getByText("Your answers are saved.").waitFor();
    await press(assessor, link(assessor, "Back to the requirement"));
    return shown;
  };
  /** What was read is taken over and saved, concluded, and confirmed by the second assessor. */
  const critical = async (page, confirmer, id, ...files) => {
    await requirement(page, new RegExp(id));
    for (const file of files) {
      await press(page, link(page, file));
      const read = page.getByRole("region", { name: /^Read from the system for/ });
      await press(page, read.getByRole("button", { name: "Fill in what was read" }));
      await accessible(page, `what was read, ${file}`);
      // One form for each kind of evidence the requirement asks for.
      const kind = (await read.getAttribute("aria-label")).replace("Read from the system for ", "");
      await press(page, page.getByRole("form", { name: kind }).getByRole("button", { name: "Save the answers" }));
      await page.getByText("Your answers are saved.").waitFor();
      await press(page, link(page, "Back to the requirement"));
    }
    for (const [form, field, value, saved] of [
      ["Is the evidence sufficient?", "Evidence check", "Sufficient", "Sufficient"],
      ["Is the requirement satisfied?", "Finding", "Satisfied", "Assessor review required"],
    ]) {
      const panel = page.getByRole("form", { name: form });
      await panel.waitFor(); // count() does not wait for the page
      // Unchanged since the last time, so it is not offered.
      const offered = await panel.getByLabel(field).locator("option", { hasText: new RegExp(`^${value}$`) }).count();
      if (offered === 0) continue;
      await choose(page, panel.getByLabel(field), value);
      for (const file of files) await press(page, panel.getByLabel(file), "Space");
      await reach(page, panel.getByLabel("Reason"));
      await page.keyboard.type("Read from the system itself");
      await press(page, panel.getByRole("button", { name: "Save" }));
      await page.getByText(`Saved: ${saved}.`).waitFor();
      const state = page.locator("dl .pair").filter({ has: page.getByText(field, { exact: true }) });
      await state.getByText(saved, { exact: true }).waitFor();
    }
    await approve(confirmer, new RegExp(`Confirmation of a critical requirement.*${id}|${id}.*Confirmation of a critical requirement`));
    await page.reload();
    const finding = page.locator("dl .pair").filter({ has: page.getByText("Finding", { exact: true }) });
    await finding.getByText("Satisfied", { exact: true }).waitFor();
    expect(true, `${id} is critical: satisfied only after a second assessor confirmed it with a passkey`);
  };
  await assessor.getByRole("region", { name: "What the AI says" }).waitFor();
  await accessible(assessor, "requirement with the AI's judgement");
  const read = await answer("key-review.csv", "No", "key | reviewed");
  expect(true, "an assessor takes over the AI's suggestion and corrects it");
  expect(read.includes("sample | yes"), "an assessor reads the cleaned text of the evidence");
  await judge(assessor, "Is the requirement satisfied?", "Finding", "Not satisfied", "key-review.csv");
  await repaired(manager, contributor, second, async () => {
    await assessor.reload();
    await answer("key-review-2.csv", "Yes");
  });
  await assessor.reload();
  await judge(assessor, "Is the evidence sufficient?", "Evidence check", "Sufficient", "key-review-2.csv");
  await judge(assessor, "Is the requirement satisfied?", "Finding", "Satisfied", "key-review-2.csv");
  await assessor.getByText("You proposed this yourself. Somebody else has to accept it.").waitFor();
  await accessible(assessor, "findings");
  expect(true, "and the requirement is satisfied after the repair, but not accepted by the same person");
  await requirement(assessor, /SDS-1\.1/);
  await judge(assessor, "Is the requirement satisfied?", "Finding", "Not applicable");

  // The critical requirements: read from GitHub, answered, concluded and confirmed by a second person.
  const changesTheRule = await collected(collector);
  await scanned(contributor, manager);
  await testedAgain({ manager, contributor, assessor, second, requirement, judge });
  await openAssessment(assessor);
  await critical(assessor, second, "SDS-2.1", RULES, CHANGES);
  await critical(assessor, second, "SDS-2.2", BUILDS);
  const third = await signIn(browser, "blue-river", "assessor3");
  await addPasskey(third);
  await openAssessment(third);
  const accepted = async (page, ...ids) => {
    for (const id of ids.length ? ids : ["SDS-2.1", "SDS-2.2"]) {
      await requirement(page, new RegExp(id));
      await page.getByLabel("Decision").selectOption({ label: "Accept" });
      await button(page, "Confirm with your passkey").click();
      await page.getByText("Your decision is saved.").waitFor();
    }
  };

  await openAssessment(manager);
  for (const state of ["Verification", "Gap analysis", "Reporting"]) await moveTo(manager, state);
  await ledToTheDraft(manager);
  const report = await reported(manager, second);
  await openAssessment(second);
  for (const id of [/SDS-1\.2/, /SDS-1\.1/, /SDS-2\.3/]) {
    await requirement(second, id);
    await second.getByLabel("Decision").selectOption({ label: "Accept" });
    await button(second, "Confirm with your passkey").click();
    await second.getByText("Your decision is saved.").waitFor();
    await second.reload();
    await second.getByText("A second person has accepted this result.").waitFor();
  }
  expect(true, "a second assessor accepts these results with a passkey");
  await accepted(third);
  expect(true, "and a third one those of the critical requirements");

  await changesTheRule();
  await addPasskey(manager);
  await openAssessment(manager);
  await manager.getByText(/There is newer evidence than the one a result rests on/).first().waitFor();
  expect(true, "a setting that changed since then stops the completion");
  await openAssessment(assessor);
  await critical(assessor, second, "SDS-2.1", RULES, CHANGES);
  await openAssessment(third);
  await accepted(third, "SDS-2.1");

  await openAssessment(manager);
  await manager.getByText("Satisfied: 4").waitFor();
  await accessible(manager, "completion");
  // The scanner report decides nothing by itself; leaving it aside is said openly.
  await manager.getByText("SDS-2.2: 1 file").waitFor();
  await manager.getByLabel("Complete the assessment without them.").check();
  await button(manager, "Confirm with your passkey").click();
  await manager.getByText("Internal review completed").first().waitFor();
  await button(manager, "Ask for a new version…").waitFor();
  await accessible(manager, "completed assessment");
  expect(true, "the manager completes the assessment");
  await manager.goto(report);
  await manager.getByText(/The results have changed since this report was created/).waitFor();
  expect(true, "and the report says that the results have changed since");
  return { second, third, collector, report, testers };
}

const RULES = "github-branch-protection.json";
const CHANGES = "github-merged-changes.json";
const BUILDS = "github-build-checks.json";

/** The report of a scanner is shown as a table, and decides nothing. */
async function scanned(contributor, manager) {
  const report = {
    SchemaVersion: 2,
    ArtifactName: "shop:1.4",
    CreatedAt: "2026-12-20T10:00:00Z",
    Results: [
      {
        Target: "app/package-lock.json",
        Vulnerabilities: [
          { VulnerabilityID: "CVE-2026-0001", PkgName: "left", InstalledVersion: "1.0", FixedVersion: "1.1", Severity: "HIGH", Title: "An invented weakness" },
        ],
      },
    ],
  };
  await openAssessment(contributor);
  await link(contributor, "Evidence").click();
  await link(contributor, "Upload evidence").click();
  await contributor.getByLabel(/^SDS-2\.2/).check();
  await contributor.getByLabel("File").setInputFiles({ name: "scan.json", mimeType: "application/json", buffer: Buffer.from(JSON.stringify(report)) });
  await button(contributor, "Upload").click();
  await link(contributor, "scan.json").waitFor({ timeout: 60_000 });
  await openAssessment(manager);
  await link(manager, "Evidence").click();
  await link(manager, "scan.json").click();
  const findings = manager.getByRole("region", { name: "Report 1", exact: true });
  await findings.getByText("CVE-2026-0001").waitFor();
  expect((await findings.innerText()).includes("shop:1.4"), "a scanner report shows its findings and what was scanned");
  await accessible(manager, "findings of a scanner");
}

/** The emails to this address; locally they are files. */
async function emailsTo(address) {
  const folder = join(homedir(), ".local/state/psc-local-check/emails");
  const names = await readdir(folder).catch(() => []);
  const all = await Promise.all(names.filter((n) => n.endsWith(".txt")).map((n) => readFile(join(folder, n), "utf8")));
  return all.filter((text) => text.startsWith(`To: ${address}\n`));
}

async function eventually(what, check) {
  for (let i = 0; i < 40; i++) {
    if (await check()) return expect(true, what);
    await new Promise((later) => setTimeout(later, 1000));
  }
  expect(false, what);
}

/** The person who was asked for evidence is told, on the screen and by email. */
async function told(contributor) {
  const bell = contributor.getByRole("link", { name: /^Notifications/ });
  await eventually("the contributor is told that something is new", async () => {
    await contributor.reload();
    await bell.waitFor();
    await contributor.waitForLoadState("networkidle");
    return (await bell.innerText()).includes("new");
  });
  await press(contributor, bell);
  await accessible(contributor, "notifications");
  await press(contributor, contributor.getByRole("link", { name: /^You were asked for evidence \(requirement / }));
  await contributor.getByRole("heading", { level: 1, name: "Evidence requests" }).waitFor();
  expect(true, "and the notice leads to the request");
  let mail = "";
  await eventually("and gets an email", async () => {
    [mail = ""] = await emailsTo("contributor@blue-river.example.test");
    return mail !== "";
  });
  expect(mail.includes("http://localhost:5173/notifications") && !/SDS|key review|sds-1/i.test(mail), "that names no content");
  await press(contributor, bell);
  await press(contributor, link(contributor, "Choose which emails you get"));
  await contributor.getByRole("checkbox", { name: "Something you are responsible for is due soon" }).waitFor();
  await accessible(contributor, "email settings");
}

/** Company 2 invites somebody of company 1, who accepts, enters and is sent away again. */
async function administered(browser, admin) {
  await addPasskey(admin);
  await press(admin, link(admin, "Administration"));
  await press(admin, link(admin, "Invite somebody"));
  await reach(admin, admin.getByLabel("Email address"));
  await admin.keyboard.type("auditor@blue-river.example.test");
  await choose(admin, admin.getByLabel("Who is it?"), "External assessor");
  await press(admin, admin.getByRole("checkbox", { name: "Read-only auditor" }), "Space");
  await type(admin, admin.getByLabel("Last day of access"), 30);
  await accessible(admin, "invite");
  await press(admin, button(admin, "Confirm with your passkey"));
  await admin.getByRole("rowheader", { name: /auditor@blue-river/ }).waitFor();
  await accessible(admin, "open invitations");
  expect(true, "an administrator invites somebody with the passkey");
  await eventually("who gets an email", async () => (await emailsTo("auditor@blue-river.example.test")).length === 1);

  const guest = await signIn(browser, "blue-river", "auditor");
  await addPasskey(guest);
  await press(guest, link(guest, "My companies"));
  await guest.getByText(/I accept the invitation/).waitFor();
  await accessible(guest, "my companies");
  await press(guest, button(guest, "Confirm with your passkey"));
  await guest.getByText(/You accepted the invitation/).waitFor();
  await press(guest, guest.getByRole("button", { name: /^Go to/ }));
  await press(guest, button(guest, "Confirm with your passkey"));
  await guest.locator("header").getByText(/Cedar/).waitFor();
  expect((await guest.getByText("Blue River Europe").count()) === 0, "the guest enters company 2 and sees nothing of company 1");

  await press(admin, link(admin, "People"));
  await accessible(admin, "people");
  await press(admin, admin.getByRole("button", { name: "Withdraw the access of auditor@blue-river.example.test" }));
  await press(admin, button(admin, "Confirm with your passkey"));
  await admin.getByText(/The access of auditor@blue-river.example.test was withdrawn/).waitFor();
  await guest.goto(`${PORTAL}/organizations`);
  await guest.getByRole("link", { name: /sign in/i }).or(guest.getByRole("button", { name: /sign in/i })).first().waitFor();
  expect(true, "and is signed out when the access is withdrawn");

  await press(admin, link(admin, "Activity log"));
  await choose(admin, admin.getByLabel("Action"), "Revoke membership");
  await admin.getByRole("rowheader", { name: "Revoke membership" }).waitFor();
  await accessible(admin, "activity log");
  expect((await admin.locator("tbody tr").count()) === 1, "the activity log shows who did it");
  await admin.setViewportSize({ width: 320, height: 700 });
  const overflow = await admin.evaluate(() => document.documentElement.scrollWidth > innerWidth);
  expect(!overflow, "and fits a narrow window");
  return guest;
}

/** Two administrators name who may sign for security tests. */
async function signatory(browser, admin) {
  const security = await signIn(browser, "blue-river", "security"); // the first sign-in makes the membership
  await addPasskey(security);
  const second = await signIn(browser, "blue-river", "admin2");
  await addPasskey(second);
  const name = "security@blue-river.example.test";
  for (const [page, says] of [[admin, `${name} was proposed.`], [second, `${name} may now sign`]]) {
    await press(page, link(page, "Administration"));
    await press(page, link(page, "People"));
    await press(page, button(page, `Test signatory: ${name}`));
    await accessible(page, "name a testing signatory");
    await press(page, button(page, "Confirm with your passkey"));
    await page.getByRole("status").filter({ hasText: says }).waitFor();
  }
  expect(true, "two administrators name who signs for security tests, each with a passkey");
  return [security, second];
}

const PRACTICE = "http://127.0.0.1:8093";
const RESULT = "security-test-sds-t-web.json";

async function practice(path, fields) {
  const sent = await fetch(`${PRACTICE}${path}`, { method: "POST", body: new URLSearchParams(fields), redirect: "manual" });
  if (sent.status !== 303) throw new Error(`the practice website answered ${sent.status}`);
}

/** The security test of SDS-2.3 against the practice website, with ZAP: planned, proven, signed, approved. */
async function permitted(browser, manager, collector) {
  await openAssessment(manager);
  await press(manager, link(manager, "Tests"));
  await manager.getByText("Needed, not planned yet; done with: OWASP ZAP", { exact: false }).waitFor();
  // The other test of the sample belongs to a requirement that does not apply; the page says so.
  await press(manager, button(manager, "Show also the 1 not needed"));
  await manager.getByText("SDS-T-TLS, for SDS-1.1", { exact: false }).waitFor();
  await press(manager, button(manager, "Plan the tests"));
  await accessible(manager, "plan security tests");
  await press(manager, button(manager, "Save the plan"));
  await manager.getByText("The plan was saved.").waitFor();
  await press(manager, button(manager, "Prove control over the website"));
  const of = async (name) => manager.locator("dl").filter({ hasText: "Content" }).locator(`dt:text-is("${name}") + dd`).last().innerText();
  await button(manager, "Check the file").waitFor();
  await practice("/file", { address: await of("Address"), content: await of("Content") });
  await press(manager, button(manager, "Check the file"));
  await manager.getByText("Control over the website is proven.").waitFor();
  await accessible(manager, "test plan");
  expect(true, "a test is planned, and control over the practice website is proven with a file");

  const [security, admin2] = await signatory(browser, collector);
  await openAssessment(security);
  await link(security, "Evidence").click();
  await link(security, "Upload evidence").click();
  await security.getByLabel(/^SDS-1\.1/).check();
  await uploadFile(security, "permission.csv", "text\nSample permission. Not legally checked.\n");
  await button(security, "Upload").click();
  await link(security, "permission.csv").waitFor({ timeout: 60_000 });
  await press(security, link(security, "Tests"));
  const document = security.getByLabel("Signed document");
  await document.waitFor();
  await document.selectOption({ index: 1 });
  await accessible(security, "sign a test plan");
  await press(security, button(security, "Confirm with your passkey"));
  await security.getByText(/You signed the plan/).waitFor();
  expect((await button(manager, /^Run/).count()) === 0, "a signed plan alone starts nothing");
  await approve(admin2, /Permission for security tests/);
  expect(true, "the signatory signs exactly this plan, and a third person approves it");
  return [security, admin2];
}

/** Stopped once, then done. */
async function ran(manager) {
  await openAssessment(manager);
  await press(manager, link(manager, "Tests"));
  await press(manager, button(manager, "Run: SDS-T-WEB"));
  await manager.getByText("SDS-T-WEB: Running").waitFor({ timeout: 60_000 });
  await manager.waitForTimeout(3000); // until its containers are there
  const running = () => execFileSync("docker", ["ps", "-q", "--filter", "label=psc.testing=psc-local-check"]).toString().trim();
  expect(running() !== "", "the test runs in containers of its own");
  await accessible(manager, "a running test");
  await press(manager, button(manager, "Stop this test: SDS-T-WEB"));
  const asked = Date.now();
  await manager.getByText("SDS-T-WEB: Stopped; there is no result").waitFor();
  while (running() !== "" && Date.now() - asked < 60_000) await manager.waitForTimeout(200);
  const took = (Date.now() - asked) / 1000;
  expect(took < 20, `and is gone ${took.toFixed(1)} s after somebody stopped it`);

  const runs = async (name) => {
    await openAssessment(manager);
    await press(manager, link(manager, "Tests"));
    const before = await manager.getByRole("link", { name: "See the result of SDS-T-WEB" }).count();
    await press(manager, button(manager, name));
    await manager.getByRole("link", { name: "See the result of SDS-T-WEB" }).nth(before).waitFor({ timeout: 180_000 });
  };
  await runs("Run again: SDS-T-WEB");
  await accessible(manager, "a finished test");
  expect(true, "the test is done and leads to its result");
}

/** Its result is concluded; then the website is repaired, tested again and the repair accepted. */
async function testedAgain({ manager, contributor, assessor, second, requirement, judge }) {
  const reads = async () => {
    await openAssessment(assessor);
    await requirement(assessor, /SDS-2\.3/);
    await press(assessor, link(assessor, RESULT));
    const read = assessor.getByRole("region", { name: /^Read from the system for/ });
    await press(assessor, read.getByRole("button", { name: "Fill in what was read" }));
    await accessible(assessor, "the result of a test");
    const found = Number(await assessor.getByLabel(/^How many weaknesses/).inputValue());
    await press(assessor, button(assessor, "Save the answers"));
    await assessor.getByText("Your answers are saved.").waitFor();
    await press(assessor, link(assessor, "Back to the requirement"));
    return found;
  };
  const found = await reads();
  expect(found > 0, `the platform counts ${found} serious weaknesses on the weak website, and an assessor confirms it`);
  await judge(assessor, "Is the requirement satisfied?", "Finding", "Not satisfied", RESULT);

  await openAssessment(manager);
  await press(manager, link(manager, "Gaps"));
  await press(manager, link(manager, "Plan a measure for SDS-2.3"));
  await manager.getByLabel("What is to be done").fill("Set the missing headers");
  await manager.getByLabel("What can happen if it is not done").fill("Pages can be shown inside other websites");
  await manager.getByLabel("Affected components, one per line").fill("practice website");
  await manager.getByLabel("Priority").selectOption({ label: "High" });
  await manager.getByLabel("Responsible person").selectOption({ label: "contributor@blue-river.example.test" });
  await type(manager, manager.getByLabel("Due date"), 10);
  await press(manager, button(manager, "Save the measure"));
  await manager.getByText("Not done since the measure was opened.").waitFor();
  const measure = manager.url();
  await accessible(manager, "a measure that needs a new test");
  await practice("/settings", { repaired: "yes" });
  await press(manager, button(manager, "Test again: SDS-T-WEB"));
  await manager.getByText(/The test was started/).waitFor();
  const again = manager.getByText("Done again, but not named as proof yet.");
  for (let i = 0; i < 90 && (await again.count()) === 0; i++) {
    await manager.waitForTimeout(2000);
    await manager.reload();
    await manager.getByRole("heading", { level: 1, name: "Measure for SDS-2.3" }).waitFor();
    await manager.getByRole("heading", { name: "Tests", exact: true }).waitFor();
  }
  expect((await again.count()) === 1, "after the repair the same test is done again under the same permission");

  await contributor.goto(measure);
  await press(contributor, contributor.getByLabel(RESULT), "Space");
  await press(contributor, button(contributor, "Report as done"));
  await contributor.getByText(/Reported\. Somebody who had no part/).waitFor();
  expect((await reads()) === 0, "the new result lists no serious weakness");
  await approve(second, /SDS-2\.3/);
  await contributor.reload();
  await contributor.getByText("Repair accepted").waitFor();
  expect(true, "and the repair is accepted because of the new test");
  await assessor.reload();
  await judge(assessor, "Is the evidence sufficient?", "Evidence check", "Sufficient", RESULT);
  await judge(assessor, "Is the requirement satisfied?", "Finding", "Satisfied", RESULT);
}

async function stopsEverything(security) {
  await openAssessment(security);
  await press(security, link(security, "Tests"));
  await press(security, button(security, "Stop everything…"));
  await press(security, button(security, "Stop all tests of the company"));
  await security.getByText("Stopped. Permissions ended: 0.").waitFor();
  expect(true, "stopping everything needs no passkey; the permission had ended with the assessment");
}

/** What was uploaded is found by its words, guidance apart from it, and the use is shown. */
async function searched(page) {
  await link(page, "Search").click();
  await page.getByRole("heading", { level: 1, name: "Search" }).waitFor();
  await page.getByLabel("Words").fill("reviewed sample");
  const hit = link(page, "key-review.csv, page 1");
  // A file can be found a moment after it was accepted (the aim is 2 minutes).
  for (let i = 0; i < 30 && (await hit.count()) === 0; i += 1) {
    await button(page, "Search").click();
    await page.getByRole("status").filter({ hasText: /The best|Nothing was found/ }).waitFor();
    if ((await hit.count()) === 0) await page.waitForTimeout(2000);
  }
  expect((await hit.count()) === 1, "evidence is found by the words in it");
  expect(!page.url().includes("sample"), "what was looked for is not in the address");
  await accessible(page, "search");
  await hit.click();
  await page.getByRole("region", { name: "Text of the file" }).filter({ hasText: "sample" }).waitFor();
  expect(true, "and opens at that page");
  await link(page, "Search").click();
  await page.getByLabel("Search in").selectOption({ label: "Guidance of the compliance pack" });
  await page.getByLabel("Words").fill("encryption");
  await button(page, "Search").click();
  await page.getByText("It explains requirements and is no evidence.").first().waitFor();
  expect((await hit.count()) === 0, "guidance of the pack is found apart from evidence");
  await accessible(page, "search guidance");
  await link(page, "Administration").click();
  await link(page, "Usage and limits").click();
  const stored = page.getByRole("row", { name: /^Stored evidence/ });
  await stored.waitFor();
  expect(/[1-9][0-9.]* (bytes|KB)/.test(await stored.innerText()), "usage and limits of the company are shown");
  await accessible(page, "usage");
}

async function connect(page, name, system, resourceLabel, resource, tokenLabel, token) {
  await press(page, button(page, "Connect a system"));
  const form = page.getByRole("form", { name: "Connect a system" });
  await form.getByLabel("Environment").selectOption({ index: 1 });
  await choose(page, form.getByLabel("System", { exact: true }), system);
  await press(page, form.getByLabel(/Use the practice system/), "Space");
  await form.getByLabel("Name for this connection").fill(name);
  await form.getByLabel(resourceLabel).fill(resource);
  await form.getByLabel(tokenLabel).fill(token);
  await accessible(page, `connect ${system}`);
  await press(page, button(page, "Confirm with your passkey"));
  const panel = page.getByRole("region", { name });
  await panel.waitFor();
  await press(page, panel.getByRole("button", { name: /^Check the connection/ }));
  return panel;
}

/** Settings are read from the practice GitHub; after a change there, the evidence has a new version. */
async function collected(admin) {
  await link(admin, "Compliance AI Platform").click();
  await link(admin, "Blue River Europe").click();
  await link(admin, "Products and environments").click();
  await admin.getByRole("link", { name: /^Connections of/ }).first().click();
  const token = "practice-github-token"; // opens only the practice server
  const code = await connect(admin, "Payments code", "GitHub", "Repository", "demo-shop/payments", "Access token", token);
  await code.getByText(/^Works/).waitFor({ timeout: 60_000 });
  expect(true, "an administrator connects the practice GitHub with a passkey, and it works");
  const builds = await connect(admin, "Builds", "Jenkins", "Folder or job", "demo-shop", "User name and API token", "practice:wrong-token");
  await builds.getByText(/^Does not work/).waitFor({ timeout: 60_000 });
  expect((await builds.getByText(/refused the credential/).count()) > 0, "a wrong credential is refused and explained");

  await press(admin, code.getByRole("button", { name: /^Choose what to collect/ }));
  const form = admin.getByRole("form", { name: "Choose what to collect" });
  await form.getByLabel("What to read").selectOption("github.branch_protection");
  await form.getByLabel("Assessment").selectOption({ label: "Check sds-1" });
  await press(admin, form.getByRole("checkbox", { name: /^SDS-2\.1/ }), "Space");
  await accessible(admin, "choose what to collect");
  await press(admin, form.getByRole("button", { name: "Save" }));
  await press(admin, code.getByRole("button", { name: /^Collect now/ }));
  const done = code.getByText("Branch protection: Done", { exact: true });
  await done.waitFor({ timeout: 60_000 });
  const connections = admin.url();
  await code.getByRole("link", { name: /^Show the evidence/ }).click();
  await admin.getByText("GitHub, demo-shop/payments").waitFor();
  await admin.getByText("Read by the platform directly from the system").waitFor();
  await accessible(admin, "collected evidence");
  expect(true, "a setting is read from GitHub and shown with its source");
  await admin.goto(connections);
  for (const [capability, id, title] of [
    ["github.merged_changes", "SDS-2.1", "Reviews of merged changes"],
    ["github.build_checks", "SDS-2.2", "Checks in the build"],
  ]) {
    await press(admin, code.getByRole("button", { name: /^Choose what to collect/ }));
    await form.getByLabel("What to read").selectOption(capability);
    await form.getByLabel("Assessment").selectOption({ label: "Check sds-1" });
    await form.getByRole("checkbox", { name: new RegExp(`^${id}`) }).check();
    await form.getByRole("button", { name: "Save" }).click();
    await code.getByRole("button", { name: new RegExp(`^Collect now: ${title}`) }).click();
    await code.getByText(`${title}: Done`, { exact: true }).waitFor({ timeout: 60_000 });
  }
  expect(true, "and so are the latest changes and the checks of the build");

  const changesTheRule = async () => {
    const changed = await fetch("http://127.0.0.1:8091/practice/settings", {
      method: "PUT",
      body: JSON.stringify({ approvalsRequired: 2 }),
    });
    expect(changed.ok, "the practice repository now asks for two approvals");
    await admin.goto(connections);
    await press(admin, code.getByRole("button", { name: /^Collect now: Branch protection/ }));
    await done.nth(1).waitFor({ timeout: 60_000 });
    await code.getByRole("link", { name: /^Show the evidence: Branch protection/ }).click();
    await admin.getByText(/^Version 2: .*\(current\)/).waitFor();
    expect((await admin.getByText(/^Version 1: /).count()) === 1, "the new reading is version 2 of the same evidence");
    await accessible(admin, "versions of evidence");
  };

  // The token is in no table, log, file or email.
  const dump = ["exec", "psc-local-check-db", "pg_dump", "-U", "postgres", "-d", "psc", "--data-only"];
  const rows = execFileSync("docker", dump, { maxBuffer: 1 << 30, timeout: 60_000 });
  expect(rows.includes("Payments code") && !rows.includes(token), "the token is not readable in the database");
  const state = join(homedir(), ".local/state/psc-local-check");
  const files = (await readdir(state, { recursive: true, withFileTypes: true })).filter((f) => f.isFile());
  const holding = [];
  for (const file of files) {
    if ((await readFile(join(file.parentPath, file.name))).includes(token)) holding.push(file.name);
  }
  expect(files.length > 10 && holding.length === 0, `nor in a log or stored file ${holding.join()}`);

  await admin.goto(connections);
  await press(admin, builds.getByRole("button", { name: "Delete Builds" }));
  await press(admin, builds.getByRole("button", { name: "Confirm with your passkey" }));
  await builds.waitFor({ state: "detached" });
  expect(true, "a connection is deleted with a passkey");
  return changesTheRule;
}

/** Requested once, checked again for the second standard, and withdrawn there. */
async function sharedOnce(manager, assessor) {
  await openAssessment(assessor, "Check sds-2");
  await press(assessor, link(assessor, "Standards"));
  await assessor.getByText("It does not count yet.", { exact: false }).waitFor();
  expect(true, "the file requested once is offered to the other standard, and does not count there yet");
  await press(assessor, button(assessor, "Check key-review.csv for this standard"));
  const check = assessor.getByRole("form", { name: "Check key-review.csv" });
  for (const box of await check.getByRole("checkbox").all()) await press(assessor, box, "Space");
  await accessible(assessor, "check of shared evidence");
  await press(assessor, button(assessor, "Accept for this standard"));
  await press(assessor, link(assessor, "SDS2-LG-1"));
  const text = assessor.getByRole("region", { name: "Text of the file" });
  await text.waitFor();
  await assessor.getByRole("spinbutton").fill("400");
  await type(assessor, assessor.getByLabel("Date the evidence is from", { exact: true }), 0);
  await press(assessor, assessor.getByLabel("I checked a configuration in it"), "Space");
  await press(assessor, button(assessor, "Save the answers"));
  await assessor.getByText("Your answers are saved.").waitFor();
  await accessible(assessor, "questions of the second standard");
  expect(true, "an assessor accepts it there and answers that standard's own question");

  await openAssessment(manager, "Check sds-2");
  await press(manager, link(manager, "Standards"));
  await press(manager, button(manager, "Withdraw key-review.csv"));
  await manager.getByLabel("Why it is withdrawn").fill("It is about another system");
  await press(manager, button(manager, "Withdraw"));
  await manager.getByText("Withdrawn: It is about another system").waitFor();
  await press(manager, link(manager, "Overview"));
  const hints = manager.getByRole("region", { name: "Needs another look" });
  await hints.getByRole("link", { name: "SDS2-LG-1" }).waitFor();
  await accessible(manager, "needs another look");
  expect(true, "withdrawn evidence asks for another look");
  await openAssessment(manager);
  await manager.getByText("Internal review completed").first().waitFor();
  expect(true, "and the result of the first standard stays as it is");
}

/** An outside assessor gets one of two linked assessments, and signs off exactly its results. */
async function signedOff(browser, manager, admin) {
  await press(admin, link(admin, "Administration"));
  await press(admin, link(admin, "People"));
  await press(admin, link(admin, "Invite somebody"));
  await reach(admin, admin.getByLabel("Email address"));
  await admin.keyboard.type("assessor@harbour.example.test");
  await choose(admin, admin.getByLabel("Who is it?"), "External assessor");
  await press(admin, admin.getByRole("checkbox", { name: "External assessor" }), "Space");
  await type(admin, admin.getByLabel("Last day of access"), 30);
  await admin.getByRole("radio", { name: "Only some assessments" }).check();
  await press(admin, admin.getByRole("checkbox", { name: /^Check sds-1 / }), "Space");
  await accessible(admin, "invite to one assessment");
  await press(admin, button(admin, "Confirm with your passkey"));
  await admin.getByRole("row", { name: /assessor@harbour/ }).getByText("1 assessment").waitFor();

  const outside = await signIn(browser, "harbour", "assessor");
  await addPasskey(outside);
  await press(outside, link(outside, "My companies"));
  await outside.getByText("1 assessment only").waitFor();
  await press(outside, button(outside, "Confirm with your passkey"));
  await outside.getByText(/You accepted the invitation/).waitFor();
  await press(outside, outside.getByRole("button", { name: /^Go to Blue River/ }));
  await press(outside, button(outside, "Confirm with your passkey"));
  await outside.locator("header").getByText(/Blue River/).waitFor();
  await link(outside, "Blue River Europe").click();
  await link(outside, "Check sds-1").waitFor();
  expect((await link(outside, "Check sds-2").count()) === 0, "an outside assessor sees the assigned assessment and not the linked one");
  await openAssessment(outside);
  await accessible(outside, "assigned assessment");
  for (const tab of ["Facts", "Scope", "Requirements", "Notes", "Evidence requests", "Shared evidence", "Search", "Gaps", "Reports"]) {
    await link(outside, tab).click();
    await outside.getByRole("heading", { level: 1 }).waitFor();
    await outside.waitForLoadState("networkidle");
    if ((await outside.getByRole("alert").count()) > 0) throw new Error(`${tab} fails for an outside assessor`);
  }
  expect(true, "and opens every area shown to them");
  await openAssessment(outside);
  await press(outside, link(outside, "Requirements"));
  await press(outside, outside.getByRole("link", { name: /SDS-1\.2/ }));
  await choose(outside, outside.getByLabel("Kind of note"), "Observation");
  await reach(outside, outside.getByLabel("Note", { exact: true }));
  await outside.keyboard.type("The review covers the sample keys");
  await accessible(outside, "requirement with notes");
  await press(outside, button(outside, "Add the note"));
  await outside.getByText("The note is saved.").waitFor();

  await openAssessment(manager);
  await press(manager, link(manager, "Notes"));
  await manager.getByText("The review covers the sample keys").waitFor();
  await accessible(manager, "notes");
  await press(manager, link(manager, "Reports"));
  await choose(manager, manager.getByLabel("Kind of report"), "Gap assessment: results of all requirements, gaps and evidence");
  await press(manager, button(manager, "Create report"));
  await manager.getByRole("heading", { level: 1, name: "Gap assessment" }).waitFor();
  expect((await manager.getByRole("heading", { name: "Sign-off by a qualified assessor" }).count()) === 0, "nobody from the company can sign off");

  await outside.goto(manager.url());
  await outside.getByText("Your recorded qualification: Sample assessor of sds-1", { exact: false }).waitFor();
  await press(outside, outside.getByRole("checkbox", { name: "I declare this for this assessment" }), "Space");
  await accessible(outside, "declaration of independence");
  await press(outside, button(outside, "Declare independence"));
  await press(outside, button(outside, "Confirm with your passkey"));
  await outside.getByText(/^Signed off by assessor@harbour/).waitFor();
  await accessible(outside, "signed report");
  await manager.reload();
  await manager.getByText("Qualified-assessor-reviewed report.").waitFor();
  await manager.getByText("The standard and the qualification are invented samples.").waitFor();
  expect((await manager.getByText(/no certification/).count()) > 0, "a qualified, independent assessor signs off, and the report says that it is no certification");
  const arrives = manager.waitForEvent("download");
  await press(manager, link(manager, "Download JSON"));
  const file = JSON.parse(await readFile(await (await arrives).path(), "utf8"));
  expect(file.signOff?.sample === true && file.label === "qualified_assessor_reviewed", "the file carries the same label");
  return outside;
}

/** What the company booked and what the month has cost; nothing is paid here. */
async function plan(admin) {
  await press(admin, link(admin, "Administration"));
  await press(admin, link(admin, "Plan and statements"));
  await admin.getByText("Business (sample)").first().waitFor();
  await accessible(admin, "plan");
  expect((await admin.getByText(/not an invoice/).count()) > 0, "the plan shows this month and that it is no invoice");
}

const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  // The first sign-in turns the invitation into a membership, so that the person can be asked.
  const contributor = await signIn(browser, "blue-river", "contributor");
  const manager = await signIn(browser, "blue-river", "manager");

  await press(manager, link(manager, "Blue River Europe"));
  await press(manager, link(manager, "Check sds-1"));
  await press(manager, link(manager, "Standards"));
  await press(manager, button(manager, "Link Check sds-2"));
  await button(manager, "End the link with Check sds-2").waitFor();
  await accessible(manager, "standards side by side");
  expect(true, "two assessments of different standards are linked");
  await press(manager, link(manager, "Evidence requests"));
  await press(manager, link(manager, "Ask for evidence"));
  await reach(manager, manager.getByLabel("Evidence", { exact: true }));
  await manager.keyboard.type("Annual key");
  await press(manager, manager.getByRole("checkbox", { name: /^Check sds-2/ }), "Space");
  await reach(manager, manager.getByLabel("Owner"));
  await manager.keyboard.type("contributor");
  await type(manager, manager.getByLabel("Due date"), 20);
  await accessible(manager, "ask for evidence");
  await press(manager, button(manager, "Ask"));
  const row = (page) => page.getByRole("row", { name: /Annual key review record/ });
  await row(manager).waitFor();
  expect((await row(manager).innerText()).includes("contributor@blue-river.example.test"), "asked with the keyboard only");
  await accessible(manager, "requests");

  await told(contributor);
  await openAssessment(contributor);
  await link(contributor, "Evidence requests").click();
  await row(contributor).waitFor();
  expect((await contributor.getByRole("row").count()) === 2, "the contributor sees the one request made to them");
  await link(contributor, "Upload for Annual key review record").click();
  await uploadFile(contributor, "key-review.csv", "key,reviewed\nsample,yes\n");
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
  await searched(manager);
  await manager.goto(requests);
  const { approvers, collector, report, testers } = await assessmentWork(browser, manager, contributor);

  const outside = await signedOff(browser, manager, collector);
  await plan(collector);
  await sharedOnce(manager, approvers[1]);

  const other = await signIn(browser, "cedar", "admin");
  await other.goto(approvers.at(-1).url()); // the page of a requirement
  await other.getByRole("alert").waitFor();
  expect((await other.getByText("Encrypt demo data").count()) === 0, "company 2 sees no requirement at the same address");
  await other.goto(requests);
  await other.getByRole("alert").waitFor();
  expect((await other.getByText("Annual key").count()) === 0, "company 2 sees nothing at the same address");
  await other.goto(requests.replace("/requests", "/gaps"));
  await other.getByRole("alert").first().waitFor();
  expect((await other.getByText("SDS-1.2").count()) === 0, "nor any gap or measure");
  await other.goto(report);
  await other.getByRole("alert").first().waitFor();
  // From within the page, because only the browser sends the session's cookie over plain http.
  const download = `/api/v1/reports/${report.split("/").at(-1)}/content?format=pdf`;
  const status = (page) => page.evaluate(async (path) => (await fetch(path)).status, download);
  const answers = [await status(manager), await status(other)];
  // 403: the sample company 2 has an administrator only. ReportsTest checks its other roles (404).
  expect(answers.join() === "200,403", `nor any report or its file (company 1, company 2: ${answers.join()})`);
  await stopsEverything(testers[0]);
  const guest = await administered(browser, other);
  const problems = [guest, outside, ...testers, collector, contributor, manager, ...approvers].flatMap((page) => page.problems);
  expect(problems.length === 0, `no error in the browser's console ${problems.join("; ")}`);
} catch (failure) {
  // The data is invented, so the pages may be shown.
  for (const page of browser.contexts().flatMap((c) => c.pages())) {
    const text = await page.locator("body").innerText({ timeout: 2000 }).catch(() => "");
    console.log(`\n-- ${page.url()}\n${text}`);
  }
  throw failure;
} finally {
  await browser.close();
}
