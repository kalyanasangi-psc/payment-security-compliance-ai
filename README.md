# Payment Security & Compliance AI Platform

Multi-tenant SaaS for payment security assessment readiness (PCI DSS, MPoC, PIN, Secure SLC, Secure Software). Readiness support only — not a certification. Project rules: [CLAUDE.md](CLAUDE.md). Design: [documentation/](documentation/).

## Layout (HLD §5)

| Path | Unit | Stack |
|---|---|---|
| `backend/` | Core SaaS backend (modular monolith) | Java 25, Spring Boot 4.2, Gradle |
| `ai-orchestrator/` | AI orchestration (LangGraph) | Python 3.13, uv |
| `evidence-collection/` | Evidence pipeline, DLP, collectors | Python 3.13, uv |
| `frontend/` | Web portal | React 19, TypeScript, Vite |
| `compliance-packs/` | Synthetic sample packs; `large-sample/generate.py FOLDER` writes an invented standard with 300 requirements for tests | JSON, Python |
| `ci-cd/` | Gate configuration and scripts | Gitleaks, Semgrep, Trivy, licence gate |
| `tools/` | Requirements, docs and licence tooling | Python, Node |

## Setup (macOS, Apple Silicon)

```bash
brew install node@26 uv gitleaks semgrep trivy syft colima docker gradle
brew install --cask temurin@25
make bootstrap
make ci
```

`make ci` runs lint, tests, secret scan, SAST, SCA/config scan, licence gate, SBOM generation and the Mermaid render check. The `Jenkinsfile` runs the same targets. Synthetic data only (CLAUDE.md §6).

## Running it locally

```bash
make local
```

Then open <http://localhost:5173> in Chrome, Edge or Firefox and choose a sample person. The command starts the database, the sign-in, the virus scanner (about 1 GB of memory), Core, the evidence service, the AI service, the testing service with its practice website and the portal, all on `127.0.0.1` only, with two invented companies and the two synthetic sample packs. Ctrl+C stops everything but the containers.

| Command | Does |
|---|---|
| `make local-stop` | Stops the containers as well; the data stays |
| `make local-reset` | Deletes the local database, uploaded files and the local keys, after asking. Needed when a sample pack or an already applied migration changed |
| `make local-check` | The same start with throw-away data, then a test through the portal's address |
| `make local-audit` | Checks, while the product runs, that nobody changed the audit since it was sealed. It only reads. The seals are made every five minutes in `~/.local/state/psc-local/audit`; they show a change of the database, but do not protect against somebody who controls this computer |
| `make demo`, `demo-stop`, `demo-reset`, `demo-check` | The guided demonstration: an invented pilot company with data of its own, always with the simulated AI. It uses the same ports, so stop `make local` first. Presenter's guide: [tools/local/demo/GUIDE.md](tools/local/demo/GUIDE.md) |

- Enter synthetic data only. Keys, packs, uploaded evidence and logs are in `~/.local/state/psc-local`, outside the source; all checkouts on a machine share them and the database.
- Safari does not keep the session over plain `http://localhost`.
- Files you upload are scanned, read and cleaned as in production, but in a child process of the evidence service, which is not a security boundary. Another reason to use synthetic files only. The virus signatures are those of the pinned image and are not updated.
- Images and scanned PDFs need Tesseract (`brew install tesseract`); without it they are rejected.
- `make local-check` also uses the product in Google Chrome, which must be installed. Nothing is downloaded for it.
- Approvals need a passkey: open “My passkeys” within 5 minutes after signing in. Each needs a second person, for example the product owner for the profile and an assessor for the scope. Use a browser profile for each person.
- What evidence shows is recorded by an assessor who did not upload it, and accepted by a third person (sample people “assessor” and “assessor2”).
- A **critical requirement** (`SDS-2.1`, `SDS-2.2`) needs evidence that the product read itself, see “Connections”. One assessor takes over what was read and concludes, a second one confirms it with a passkey under “Reviews”, a third one accepts it (“assessor3”). If the evidence or an answer changes, this starts again.
- Reports of scanners (SARIF, Trivy JSON, CycloneDX) can be uploaded; their findings are shown and decide nothing.
- A requirement that is not satisfied is fixed under “Gaps”: plan a measure, upload the proof after that, report it. Somebody who had no part in it accepts it, then the requirement is judged again.
- “Reports” makes a copy of the results as PDF, Excel and JSON. The final review needs a gap assessment. A second person can approve a report. In the PDF only Latin, Greek and Cyrillic letters are shown.
- **AI.** Under “AI help” of an assessment the AI reads the evidence, suggests answers and measures, and gives its judgement; a requirement's page offers a second opinion. Nothing counts until a person accepts it, and whoever started the AI cannot accept its judgement. By default a simulated model runs: free, and its answers mean nothing.
- `make local AI=claude` uses Claude through Anthropic's API instead. **It costs money and sends requirement text, evidence text and the chat to Anthropic: use invented data only.** It needs a key in `~/.config/psc-local/anthropic.key` that only you can read (`chmod 600`); create the key in a workspace of its own in the Anthropic Console, with a monthly limit there and automatic top-up off. Never paste the key anywhere else. Guidance of the compliance pack is not sent.
- At most $50 a month are spent, counted in `~/.local/state/psc-ai-spend.json` for the product and `make ai-eval` together; `make local-reset` keeps that file. When the limit is reached the AI stops and people go on without it.
- “Facts” of an assessment holds what the rules for scope and applicability need to know. Describe the environment in the chat there, then confirm what the AI noted; without AI, answer the questions directly. The simulated AI only understands lines such as `Manages keys: yes` or `payment-api stores demo data: no`. Whoever answers cannot approve what follows from it.
- Chat texts are encrypted with `~/.local/state/psc-local/keys/data.key`; without that file they cannot be read any more.
- “Search evidence” finds pages of evidence by the words in them; “Search” inside an assessment also finds guidance of the compliance pack. It compares words, not meaning, and knows word forms in English only.
- **Connections.** “Products and environments” leads to the connections of a product. Tick “Use the practice system” to try them without a real system: GitHub with repository `demo-shop/payments` and token `practice-github-token`, Jenkins with folder `demo-shop` and `practice:practice-jenkins-token`. These are our own imitations with invented data on this machine. Connecting needs a passkey; whoever connects or collects cannot judge the evidence.
- To connect a **real GitHub repository** (a test repository without company data): on GitHub open Settings, Developer settings, Fine-grained tokens. Choose only this repository, a short expiry, and *read* access to Administration, Checks, Code scanning alerts, Commit statuses, Dependabot alerts, Pull requests and Secret scanning alerts. Type the token into the portal yourself. Only read requests go to `api.github.com`. What is read is not given to the real AI model. Delete the token on GitHub afterwards.
- **Tests.** “Tests” of an assessment shows which security tests the compliance pack asks for. Only our own practice website, <http://127.0.0.1:8093>, can be tested, only with harmless tests. Load the scanner once with `make testing-zap` (OWASP ZAP, about 1.05 GB from `ghcr.io`); without it its tests are “blocked”, never “passed”. The way: two administrators name who signs for tests (“admin”, “admin2”, for “security”); the manager plans the test and proves control over the website (put the file there on its start page); “security” uploads a document and signs; a third person approves under “Reviews”; then the test can be started and stopped. The result is evidence that an assessor judges. After a weakness: plan a measure, switch the practice website to “repaired”, “Test again”, report the fix. Nothing here replaces an ASV scan or a penetration test, and whether a signed document is legally valid is not checked.
- **Several standards.** “Standards” of an assessment links it with one of the other sample standard for the same environment. A request for evidence can then name both. The file is only *offered* to the second one; an assessor who did not contribute it checks it there and answers that standard's own questions. There is no combined score, and the sample control library behind it is invented.
- **Outside assessor.** The administrator can invite `assessor@harbour.example.test` as “External assessor”, limited to single assessments. The sample person “Outside assessor” accepts under “My companies”, sees only those, writes notes and signs off a report whose results are all decided. The recorded qualification for `sds-1` is invented, like the standard; every report still says that it is no certification.
- **Plan.** “Plan and statements” under “Administration” shows an invented plan, its price and what the month has cost. Nothing is paid and it is no invoice.
- “Needs another look” on the overview of an assessment names results that may be outdated. It changes nothing; ask for a new version to assess again.
- “Usage and limits” under “Administration” shows what a company uses and may use. Change the limits with the `psc.quota` settings of Core.
- Notifications also come as emails. Locally they are files in `~/.local/state/psc-local/emails`; none is sent.
- “Administration” (sample person “admin”) invites people, withdraws access, decides about lost passkeys and shows the activity log. The sign-in page knows only the sample people; to try an invitation, let the administrator of company 2 invite one of company 1, who accepts it under “My companies”.
- The sample companies are written straight to the database, so their creation is not in the audit trail. What you do in the portal is.
