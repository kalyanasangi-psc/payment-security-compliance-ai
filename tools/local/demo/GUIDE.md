# Guided demonstration

About 30 minutes. You show how an assessment goes from a description to a reviewed report, and where people decide.

## Before the meeting

```bash
make demo
```

Then open <http://localhost:5173> in Chrome. The demonstration has its own data. It never opens the data of `make local`, and refuses to start while that one runs. To stop it, press Ctrl+C and then run `make demo-stop`; the data stays. Start each meeting with fresh data: Ctrl+C, `make demo-reset`, `make demo`, then add the passkeys again. The first start downloads software, so do it before the meeting.

Sign in as the people below, each in a **Chrome profile of its own**; on the sign-in page you only choose a name. Tabs and windows of one profile share one sign-in: signing in as the next person there replaces the one before. The top of every page says as whom you are signed in, for example "Mossbridge Pay (invented), Compliance manager". The product owner and the assessor each add a passkey under **My passkeys**, within five minutes after signing in; do that before the meeting.

| Person | Decides or does |
|---|---|
| Compliance manager (`manager@`) | leads the assessment |
| Product owner (`owner@`) | confirms the profile, reviews the report |
| Evidence contributor (`contributor@`) | brings the files |
| Internal assessor (`assessor@`) | decides what applies and every result |

The files to paste or upload are in `tools/local/demo/files`.

## Say this first

- The company Mossbridge Pay, its systems, its files and the standard "SDS" are **invented**. This is not PCI DSS. Its content follows when the rights and the qualified reviewers are there.
- The **AI is simulated**: fixed rules on this computer play its part. The steps, limits and approvals around it are the real ones. How well a real model judges is not shown here: the simulated judgement looks only for a word such as "not" in the first line of a file, and the simulated second opinion **always agrees**.
- The result is an internal readiness assessment, **no certification**. It replaces no qualified assessor and no laboratory.
- Nothing you enter leaves this computer. Enter no real data of a customer, also not as an example.

## The steps

| # | Who | What you do | What to say |
|---|---|---|---|
| 1 | Manager | **Mossbridge Europe** → **New assessment**: name "Autumn review", product "Ticket checkout", environment "Production", compliance pack "Synthetic Demo Standard 1 (test only)". Then **AI help** → **Switch on** | The AI leads from step to step. It stops wherever a person has to decide |
| 2 | Manager | **Facts**: paste `1-our-environment.txt`, **Send**. Confirm the six notes. Then **Products and environments** → **Architecture of Production** → **Confirm this version** | The AI reads facts and systems from plain words. They count only once confirmed |
| 3 | Manager, owner | **Overview** → **Continue with: Profile confirmation**. The owner opens **Reviews** and approves with the passkey | The person who asks never approves |
| 4 | Manager | **Scope**: confirm that both components are in scope | The AI proposes; leaving something out would need evidence and a second person |
| 5 | Assessor | **Reviews**: approve "Requirement does not apply" for SDS-2.1, SDS-2.2 and SDS-2.3 | It follows from the confirmed facts by a fixed rule. It still needs an assessor |
| 6 | Manager, contributor | **Evidence requests**: **Change** the owner of both to the contributor. The contributor uploads `2-database-encryption.txt` and `3-key-review.txt` with **Upload**. When the checks passed, the manager sets both to "Collected" | The AI asked for exactly what the standard wants. Files are checked for malware, card numbers and secrets first |
| 7 | Manager | **Tests**: **This test cannot be done**, "The owner of the system does not permit it", with a reason | A test without permission is never counted as passed |
| 8 | Assessor | **Requirements** → SDS-1.2 → the file: **Take over**, **I read the document**, **Save the answers**, back; evidence "Sufficient", finding "Satisfied". Then **Requirements** → SDS-1.1 → open `2-database-encryption.txt` and read it. Then **Reviews**: approve its finding with a comment | The AI names the passage it relies on, and this is where a second opinion stands. The assessor reads the file and decides. If the second opinion is missing, a written reason is required |
| 9 | Manager | **Gaps** → **Plan a measure for SDS-1.1**, fill it in, save. Then **Overview** → **Continue with: Reporting** | Each gap has somebody responsible and a date |
| 10 | Manager, owner | **Reports** → **Gap assessment**, show "AI-generated draft", **Ask for a review**. The owner approves under **Reviews**. Then **Download PDF** | The numbers come from the records, never from the AI. Its texts are marked |

The next step of the AI takes up to half a minute. A page that shows old data is loaded again.

## What the demonstration does not prove

- That the second opinion finds mistakes: the simulated one always agrees.
- How well a real AI model judges. Measured so far on invented examples only, and no qualified reviewer has released it.
- PCI DSS or another real standard.
- Operation for many customers, hosting, penetration test: not done yet.
- Security tests of other systems: only harmless ones against our own practice website exist, and they are not part of these steps.

## If something goes wrong

| What you see | What helps |
|---|---|
| "Nothing was sent" at the passkey | Once more; the passkey belongs to the Chrome profile it was made in |
| "This file was accepted as evidence for this product already" | The data is from an earlier showing: **Upload it again anyway** |
| **Switch on** or **Continue with** is missing | Read what the page says there. "Only these roles can…": somebody else is signed in; sign in as the manager in their own Chrome profile, what was entered stays. "Missing for…": do what is listed first. **Switch off** is shown: the AI is on already |
| The AI does not go on | **AI help** says what it waits for |
| Anything else | Ctrl+C, `make demo-reset`, `make demo`, and add the passkeys again |

Afterwards fill in [FEEDBACK.md](FEEDBACK.md) together. `make demo-check` goes through these ten steps in Chrome by itself.
