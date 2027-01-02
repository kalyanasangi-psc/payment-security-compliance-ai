// Goes through the guided demonstration (GUIDE.md) in a real Chrome, step by step as the presenter
// does, on the running demonstration (`make demo-check`). Every step that the guide names is here in
// the same order and with the same words, so a change of the product that breaks the demonstration
// is found before a customer sees it.
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { accessible, addPasskey, button, chromium, expect, link, moveTo, openAssessment, signIn, type } from "../steps.mjs";

const NAME = process.env.PSC_DEMO_ASSESSMENT ?? "Autumn review";
const file = (name) => fileURLToPath(new URL(`files/${name}`, import.meta.url));
const open = (page) => openAssessment(page, NAME, "Mossbridge Europe");
const person = (browser, name) => signIn(browser, "mossbridge", name);

async function tab(page, name) {
  await open(page);
  await link(page, name).click();
}

/** Waits on the page "AI help" until the assessment stops there for this reason. */
async function stopsFor(manager, text) {
  await tab(manager, "AI help");
  const lead = manager.getByRole("region", { name: "Let the AI lead" });
  await lead.getByText(text).waitFor({ timeout: 150_000 });
  return lead;
}

/** What others do appears when the page is loaded again. */
async function until(page, locator) {
  for (let n = 0; n < 30 && !(await locator.isVisible()); n++) {
    await page.waitForTimeout(2000);
    await page.reload();
    await page.getByRole("heading", { level: 1 }).waitFor();
    await page.waitForTimeout(500);
  }
  await locator.waitFor();
}

/** Decides one waiting review, with the passkey. */
async function decides(page, name, comment) {
  await link(page, "Reviews").click();
  await page.getByRole("row").filter({ hasText: NAME }).getByRole("link", { name }).first().click();
  await page.getByRole("radio", { name: "Approve" }).check();
  if (comment) await page.getByLabel("Comment").fill(comment);
  await button(page, "Confirm with your passkey").click();
  await page.getByText("Your decision was saved.").waitFor();
}

const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  // 1. The assessment is created and the AI leads it.
  const manager = await person(browser, "manager");
  await link(manager, "Mossbridge Europe").click();
  await link(manager, "New assessment").click();
  await manager.getByLabel("Name of the assessment").fill(NAME);
  await manager.getByLabel("Product").selectOption({ label: "Ticket checkout" });
  await manager.getByLabel("Environment").selectOption({ label: "Production (Production)" });
  await manager.getByLabel("Compliance pack").selectOption({ label: "Synthetic Demo Standard 1 (test only)" });
  await button(manager, "Create assessment").click();
  await manager.getByRole("heading", { level: 1, name: NAME }).waitFor();
  await tab(manager, "AI help");
  await button(manager, "Switch on").click();
  expect(true, "1. the manager creates the assessment and lets the AI lead");

  // 2. The manager describes the environment in the chat; the AI notes it, a person confirms it.
  await stopsFor(manager, /Please confirm the facts/);
  await tab(manager, "Facts");
  await manager.getByLabel("Your message").fill(await readFile(file("1-our-environment.txt"), "utf8"));
  await button(manager, "Send").click();
  const notes = [
    "Yes: Does this environment store demo data?",
    "Yes: Does your team manage encryption keys in this environment?",
    "No: Does your team change the software of this environment?",
    "No: Does this environment have a public website?",
    "Yes: Does this component store demo data? (checkout-service)",
    "Yes: Does this component store demo data? (ticket-database)",
  ];
  await button(manager, notes[5]).waitFor({ timeout: 90_000 });
  await manager.getByText("The AI read this. Please check it").nth(5).waitFor({ timeout: 60_000 });
  await accessible(manager, "facts");
  for (const note of notes) {
    await button(manager, note).click();
    await button(manager, note).waitFor({ state: "detached" });
  }
  expect(true, "2. the AI notes six facts from the description, and the manager confirms each");

  await link(manager, "Compliance AI Platform").click();
  await link(manager, "Mossbridge Europe").click();
  await link(manager, "Products and environments").click();
  await manager.getByRole("link", { name: "Architecture of Production" }).click();
  const confirmed = manager.getByRole("heading", { name: "Version 1: Confirmed" });
  const fresh = manager.getByRole("heading", { name: "Version 1: Not confirmed yet" });
  await fresh.or(confirmed).waitFor({ timeout: 60_000 });
  await accessible(manager, "architecture");
  // It is confirmed already when the demonstration is shown a second time on the same data.
  if (await fresh.isVisible()) await button(manager, "Confirm this version").click();
  await confirmed.waitFor();
  expect(true, "   and the picture of the systems that the AI read");

  // 3. The product owner confirms the profile.
  await open(manager);
  await moveTo(manager, "Profile confirmation");
  const owner = await person(browser, "owner");
  await addPasskey(owner);
  await decides(owner, /Profile confirmation/);
  expect(true, "3. the product owner confirms the profile with a passkey");

  // 4. The AI proposes the scope; the manager confirms.
  await stopsFor(manager, /The next step needs something from a person/);
  await tab(manager, "Scope");
  for (const component of ["ticket-database", "checkout-service"]) {
    await button(manager, `Confirm that ${component} is in scope`).click();
    await manager.getByText(`You confirmed that “${component}” is in scope.`).waitFor();
  }
  await accessible(manager, "scope");
  expect(true, "4. the AI proposes what is in scope, and the manager confirms it");

  // 5. What does not apply follows from the confirmed facts, and counts only after an assessor agreed.
  const assessor = await person(browser, "assessor");
  await addPasskey(assessor);
  for (const id of ["SDS-2.1", "SDS-2.2", "SDS-2.3"]) await decides(assessor, new RegExp(id.replace(".", "\\.")));
  expect(true, "5. three requirements do not apply, and an assessor approves each");

  // 6. The AI asked for the evidence; the contributor brings it, the assessor records what it shows.
  await stopsFor(manager, /The evidence has been asked for/);
  const contributor = await person(browser, "contributor");
  const wanted = [
    ["Encryption-at-rest configuration", "2-database-encryption.txt"],
    ["Annual key review record", "3-key-review.txt"],
  ];
  const change = async (title, field, value) => {
    await until(manager, button(manager, `Change ${title}`));
    await button(manager, `Change ${title}`).click();
    await manager.getByLabel(field).selectOption(value);
    await button(manager, "Save").click();
    await button(manager, "Save").waitFor({ state: "detached" });
  };
  await tab(manager, "Evidence requests");
  for (const [title] of wanted) await change(title, "Owner", { label: "contributor@mossbridge.example.test" });
  for (const [title, name] of wanted) {
    await tab(contributor, "Evidence requests");
    await until(contributor, link(contributor, `Upload for ${title}`));
    await link(contributor, `Upload for ${title}`).click();
    await contributor.getByLabel("File").setInputFiles(file(name));
    await button(contributor, "Upload").click();
    const uploaded = contributor.getByRole("row", { name: new RegExp(name) });
    const again = button(contributor, "Upload it again anyway");
    await uploaded.or(again).waitFor({ timeout: 30_000 });
    // The product knows the file when the demonstration is shown a second time on the same data.
    if (await again.isVisible()) await again.click();
    await uploaded.waitFor({ timeout: 30_000 });
  }
  for (const [, name] of wanted) {
    await until(contributor, contributor.getByRole("row", { name: new RegExp(name) }).getByText("Checks passed"));
  }
  await tab(manager, "Evidence requests");
  for (const [title] of wanted) await change(title, "State", { label: "Collected" });
  expect(true, "6. the contributor brings the two pieces of evidence the AI asked for");

  // 7. A test nobody permitted is not done, and the product says so instead of passing it.
  await stopsFor(manager, /1 test\(s\) await authorization/);
  await tab(manager, "Tests");
  await button(manager, "This test cannot be done: SDS-T-TLS").click();
  await manager.getByLabel("Why", { exact: true }).selectOption({ index: 1 });
  await manager.getByLabel("Explain it").fill("Nobody has signed the permission for tests yet. It is planned for spring.");
  await accessible(manager, "a test that cannot be done");
  await button(manager, "Save").click();
  await button(manager, "The test can be done after all: SDS-T-TLS").waitFor();
  expect(true, "7. the test without a permission is recorded as not done, with the reason");

  // 8. The AI judges the evidence and checks itself; only what people decide counts.
  await stopsFor(manager, /Decisions of a person are waiting/);
  expect(true, "8. the simulated AI judges the evidence, adds a second opinion and waits for people");

  // The good result: an assessor reads the record, takes over what the AI found, and concludes.
  await tab(assessor, "Requirements");
  await assessor.getByRole("link", { name: /SDS-1\.2/ }).click();
  await link(assessor, "3-key-review.txt").click();
  const found = assessor.getByRole("region", { name: /^Suggestion of the AI/ });
  await found.getByRole("button", { name: "Take over" }).click();
  await assessor.getByText(/The answers are filled in/).waitFor();
  await assessor.getByLabel("I read the document").check();
  await accessible(assessor, "the evidence with the AI's suggestion");
  await button(assessor, "Save the answers").click();
  await assessor.getByText("Your answers are saved.").waitFor();
  await link(assessor, "Back to the requirement").click();
  for (const [form, field, value] of [
    ["Is the evidence sufficient?", "Evidence check", "Sufficient"],
    ["Is the requirement satisfied?", "Finding", "Satisfied"],
  ]) {
    const panel = assessor.getByRole("form", { name: form });
    await panel.getByLabel(field).selectOption({ label: value });
    await panel.getByLabel("3-key-review.txt").check();
    await panel.getByLabel("Reason").fill("The record names the date, the number of keys and two reviewers.");
    await panel.getByRole("button", { name: "Save" }).click();
    await assessor.getByText(`Saved: ${value}.`).waitFor();
    // The new state is loaded after that, and empties the forms.
    const state = assessor.locator("dl .pair").filter({ has: assessor.getByText(field, { exact: true }) });
    await state.getByText(value, { exact: true }).waitFor();
  }
  expect(true, "   an assessor reads the key review and records the requirement as satisfied");

  await tab(assessor, "Requirements");
  await assessor.getByRole("link", { name: /SDS-1\.1/ }).click();
  await link(assessor, "2-database-encryption.txt").click();
  await assessor.getByRole("region", { name: "Text of the file" }).getByText("The ticket database is not encrypted at rest.").waitFor();
  await decides(assessor, /Finding acceptance: SDS-1\.1/, "I read the record. The database is not encrypted.");
  expect(true, "   and confirms that the other one is not, with the passkey");

  // 9. The gap gets a measure; then the AI writes the draft of the report.
  await stopsFor(manager, /Gaps are open/);
  await tab(manager, "Gaps");
  await manager.getByRole("link", { name: "Plan a measure for SDS-1.1" }).waitFor();
  await accessible(manager, "gaps");
  await link(manager, "Plan a measure for SDS-1.1").click();
  await manager.getByLabel("What is to be done").fill("Encrypt the disks of the ticket database and its backups");
  await manager.getByLabel("What can happen if it is not done").fill("Whoever gets hold of a disk can read the data of customers");
  await manager.getByLabel("Affected components, one per line").fill("ticket-database");
  await manager.getByLabel("Priority").selectOption({ label: "High" });
  await manager.getByLabel("Responsible person").selectOption({ label: "contributor@mossbridge.example.test" });
  await type(manager, manager.getByLabel("Due date"), 30);
  await button(manager, "Save the measure").click();
  await button(manager, "Work has started").waitFor();
  expect(true, "9. the manager plans a measure for the gap");

  await open(manager);
  await moveTo(manager, "Reporting");
  await stopsFor(manager, /The last decision is made by a person/);
  expect(true, "   and the AI writes the draft of the report");

  // 10. The report says that an AI wrote a part of it until a person has reviewed it.
  await tab(manager, "Reports");
  await link(manager, "Gap assessment").click();
  await manager.getByRole("region", { name: "Written by an AI" }).waitFor();
  await manager.getByText("AI-generated draft").first().waitFor();
  await accessible(manager, "the draft of the report");
  await button(manager, "Ask for a review").click();
  await manager.getByText("The review was asked for.").waitFor();
  await decides(owner, /Review of a report/);
  await manager.reload();
  await manager.getByText("Customer-reviewed report.").waitFor();
  const arrives = manager.waitForEvent("download");
  await link(manager, "Download PDF").click();
  expect((await readFile(await (await arrives).path())).subarray(0, 5).toString() === "%PDF-", "10. the product owner reviews the report, and it is downloaded as PDF");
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
