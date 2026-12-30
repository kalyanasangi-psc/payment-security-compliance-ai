# ADR-0022 — Target authority model and two-person test authorization

| Status | Proposed · rev 2 · 2026-11-30 (SR-01, SR-03, SR-22 applied) |
|---|---|
| Sources | P08-S45, P09-S48, M-03, R-03, SECURITY_REVIEW |

## 1. Two kinds of target

A proof of control over a **name** never authorizes testing of the **IP addresses** that name resolves to (SR-01).

| Target kind | What it authorizes | Proof | Re-verified at execution |
|---|---|---|---|
| **L7 hostname** (`https://host[:port]/path`) | HTTP(S) tests sent with that exact Host/SNI, through the out-of-task egress proxy (ADR-0012). No port scans, no network-layer tests. | DNS TXT token at `_psc-challenge.<host>`, or HTTP file at `/.well-known/psc-challenge/<token>` fetched **from each resolved IP with the Host header and no redirects**, through the SSRF-safe proxy | TXT/file still present; proxy connects only with the approved Host/SNI |
| **Network / IP** (address or CIDR + ports) | Network-layer tests (port and vulnerability scans) | Either (a) an Elastic IP / ENI public IP owned by an AWS account linked through a verified collector connection, checked via the AWS API at signing **and** immediately before execution; or (b) RDAP registrant match **and** a signed letter from the testing signatory **and** platform Testing Operations review | Ownership re-checked; mismatch → Blocked |
| **Third-party hosted** (SaaS, payment provider, managed hosting) | As authorized by the third party | Written third-party authorization verified by platform Testing Operations through a contact obtained independently of the customer | Authorization not expired |

**Shared edges are banned for IP-pinned tests:** a maintained deny list of provider-shared ranges (CloudFront, API Gateway, Global Accelerator, other CDN and shared load-balancer ranges, refreshed from published provider IP lists) rejects network tests against them. L7 tests to hostnames on shared edges are allowed only through the proxy with Host/SNI pinning.

Verifications expire after 90 days. A target without a valid proof cannot be included in a signed job (ADR-0012).

## 2. Two-person authorization

- The **authorization record** (M-03) is created by Core from the plan: Core computes `planDigest` (tests, targets, profiles, windows, limits) and the hash of the uploaded signed document. The **testing signatory** (Organization Administrator or Security Manager designated by two tenant admins) signs over `planDigest` with a WebAuthn step-up bound to that digest (ADR-0028).
- **Plan approval** must be by a different principal than the signatory and the plan author; the approval carries `If-Match` on the plan version.
- **Intrusive profiles and all network/IP targets of kind (b)** additionally require a platform **Testing Operations** approver (workforce identity, step-up).
- Customers can **revoke** an authorization or **cancel** a job at any time without step-up (stopping is always easy; starting is hard).
- Shared Phase 4a scanner IPs are published with guidance to allowlist them only for the test window.

**Security / Compliance.** Closes the attack-as-a-service path; satisfies "verified target ownership or testing authority" and independent authorization.
**Requirement impact.** FR-TEST-04, FR-TEST-14, FR-TEST-15, FR-TEST-17.
**Open.** Legal templates (B-05); AWS penetration-testing policy (HLD-O6).

**Amendment 1 · 2026-12-29 (milestone M7, approved with the M7 plan). First form, on this machine only.** Narrower than the decision above until M8; nothing in it is given up.
1. **One target.** Only our own practice website (`https://practice.psc.test:8443`) can be planned. The address is a constant in the code of Core; there is no setting for another one, and without the port of the website (local and test profiles only) there is none. The testing service and the network of the test refuse other addresses too (part 2).
2. **Harmless tests only.** Attacking profiles are not offered, and the database refuses a plan that contains one. The platform's own approval for them (`adminApproveIntrusiveProfiles`) is not built.
3. **Proof** by a file at `/.well-known/psc-challenge/<proof id>` with exactly the given content, valid for 90 days, checked when the plan is signed and approved, and again right before a test (part 2). DNS and the other proofs are refused with a clear message until M8.
4. **Three people.** Two administrators name a testing signatory, and nobody names themself. The signatory signs the text of the plan (its fingerprint is the SHA-256 of the stored text) with the passkey and names a document that they uploaded and that passed the file checks. Somebody who neither wrote any version of the plan nor signed it approves it as a review. A new version of the plan ends both. Core and the database check this independently, with one difference: the database compares accounts, Core also their email addresses, because one person may have two accounts from two identity providers. A person with two different addresses cannot be recognised; this risk remains.
5. **Stopping** needs no passkey: whoever sees the tests of the company, except guests and auditors, withdraws a permission; administrators, compliance and security managers end all of them. Ending a permission is a transaction of its own per permission and needs neither the pack nor the state of the assessment, and the request limit does not apply; the answer says if a permission could not be ended. Closing, cancelling or replacing an assessment version ends its permission too; the testing states of its requirements stay as they were at that moment.
6. **No test is left out.** A requirement with a needed test that is not done cannot be Satisfied (G14), the way from collecting to validation is closed while a permitted test has not run, and completion checks the needed tests again (G12).
7. **Legal validity is not checked.** The portal says so. No real system can be tested before the legal template (B-05) exists.

**Amendment 2 · 2026-12-29 (milestone M7, approved with the M7 plan). Running a permitted test.**
1. **Starting** a permitted test needs no new permission, but Core looks at everything again three times: at the start, when the job is handed out (then the proof file is fetched again too) and when the result arrives. The plan's time window, limits, profile and target cannot be exceeded. One test of a plan runs at a time, at most 20 an hour per company, and companies take turns. While a test runs Core looks again every 15 seconds, so that it also ends when, for example, somebody's access ends.
2. **Stopping one test** needs no passkey; whoever may withdraw the permission may stop the test. Whatever ends the permission stops its tests; the database does that itself. When a person stops being a signatory, everything they signed ends, and being named again does not bring it back.
3. **Who judges.** Whoever started the test or wrote a version of its plan neither records what the result shows nor confirms the result; Core and the database enforce it. The platform counts the findings listed in the report itself; an assessor confirms the number, and a different answer is visible as such.
4. **Done for whom.** A test counts as done only for the requirements whose evidence its result is; one that begins to apply later needs a new run.
5. **"Test again".** If the pack has an automatic test for a requirement, its repair is accepted only with the result of a test that started after the measure was opened and ended before the fix was reported. While that test cannot run on a machine, the repair cannot be accepted there. The same test may be started again as long as the permission is valid.
