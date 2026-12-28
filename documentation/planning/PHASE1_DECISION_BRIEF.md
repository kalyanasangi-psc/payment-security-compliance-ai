# Phase 1 decision brief

| Field | Value |
|---|---|
| For | The product owner |
| Status | **Two of six decided** (2026-12-22). Decision 1: Europe gets the first cell (D-21). Decision 2: OpenTofu (D-22). The rest are proposals; an approved answer is recorded in `APPROVAL_DECISIONS.md` and, where stated, in an ADR |
| Date | 2026-12-22. AWS, HashiCorp and OpenTofu pages were read on this date and change often; re-check before acting |
| Basis | `../review/PHASE1_EXIT_REVIEW.md` §4 |

Phase 1 cannot exit until these are answered. Decisions 1 to 3 come first: the cell, the disaster recovery drill (gate 22) and image signing (gate 24) all wait for them.

| # | Decision | Recommendation | What you need to provide |
|---|---|---|---|
| 1 | Launch region (B-03) | **Decided: Europe first** (D-21), then the USA, India and the Middle East | Confirmation of the exact regions (ADR-0024 rev 3 proposes Frankfurt, Ireland and Stockholm) |
| 2 | Terraform or OpenTofu (ADR-0014) | **Decided: OpenTofu** (D-22) | Nothing more |
| 3 | AWS dev account | Approve non-production accounts with a monthly cap | Account owner and the cap |
| 4 | Database engine (HLD-O7) | **Decided: RDS for PostgreSQL 18, Multi-AZ DB instance** (D-28) | Nothing more |
| 5 | Independent verifiers | Engage them now, to start once the cell runs | Names or a budget |
| 6 | Unbuilt Phase 1 scope | Keep retrieval, the metering record model and the metrics exporter in Phase 1 | Yes or no |

## 1. Launch region (B-03)

**What limits the choice**

- Tenant data, the DR region and model inference must stay in one geography, and global inference profiles are denied by default (ADR-0024, NFR-PRV-01).
- Decision D-19 puts the audit anchors, the approvers' keys and the CloudTrail bucket in a **third region of the same geography** (ADR-0017 amendment 2). A geography therefore needs three regions.

**What each geography offers.** Model columns show whether Amazon Bedrock lists a profile that stays in the geography [1].

| | EU | US | India |
|---|---|---|---|
| AWS regions [2] | 6 (Frankfurt, Ireland, Milan, Paris, Spain, Stockholm) | 4 | **2** (Mumbai, Hyderabad) |
| Meets D-19 (three regions) | Yes | Yes | **No** |
| Claude Opus 5.6 | No (global only) | Yes | No (global only) |
| Claude Sonnet 5.6 | No (global only) | Yes | Yes |
| Claude Opus 5.5 and Sonnet 5.5 | Yes | Yes | No (global only) |
| Claude Opus 5 and Sonnet 5 | Yes | Yes | Yes |

London and Zurich are left out of the EU column because they are outside the EU. AWS also says that a profile's prefix alone does not show where requests can be routed [3], so the destination regions of the chosen profile must be checked before sign-off.

**Options**

- **EU or US.** No design change. The US offers the newest models first; the EU currently stops at the 5.5 models.
- **India.** Opus 5, Sonnet 5 and Sonnet 5.6 are available inside India. Two things need work:
  - D-19 must be amended, because there is no third region. For example, the anchors could sit in the DR region under a separate account. That weakens protection if the DR region is lost or compromised, so it needs a security review.
  - Legal advice on the Reserve Bank of India's payment-data storage rules. Its FAQ extends them to service providers and third-party vendors, with the authorised payment operator responsible [4]. The platform blocks full card numbers and transaction payloads by default, but customers may still ask for India-only storage.

- **Middle East** (added after your answer). Bedrock lists no Claude profile that stays in the geography: UAE, Bahrain and Israel offer global routing only [1], which our policy denies by default. Those regions are also in three different countries [2], so a customer who needs data kept in-country has no second region for recovery.

**Decided 2026-12-22 (D-21).** Customers are expected in India, the Middle East, the USA and Europe. Europe gets the first cell, and the others follow as separate cells. ADR-0024 rev 3 lists what each needs first.

## 2. Terraform or OpenTofu (ADR-0014)

| | Terraform | OpenTofu |
|---|---|---|
| Licence | BUSL 1.1; becomes MPL 2.0 four years after each release [5] | MPL 2.0 [6] |
| Our licence policy | **Forbidden** (needs an exception) | Allowed with notice, pending the legal confirmation already open for MPL |
| Baseline (P03-S11, CLAUDE.md §3) | Matches | **Deviation**, needs your approval |
| State encryption in the tool | Not checked | Built in, with AWS KMS as a key provider [7] |

The Terraform licence permits production use and does not treat internal use as a competing offering [5]. The obstacle is our own policy, not an obvious breach; whether BUSL is acceptable is a question for legal.

**Recommendation: OpenTofu.** It needs no exception to our own policy. The cost of being wrong is low: ADR-0014 already requires code that works with both tools, and OpenTofu describes migration from Terraform as reversible [8]. Choose Terraform if you need HashiCorp or IBM support, or if a customer requires it.

Approving this also answers whether a command-line tool may be installed for local `fmt` and `validate` (1.7 question 3): yes, for OpenTofu.

## 3. AWS dev account

**Cost.** `ESTIMATES.md` §3 gives order-of-magnitude list prices, to be re-priced once the region is fixed:

| Item | Monthly estimate |
|---|---|
| Pilot production cell | $7,000–17,000 |
| Non-production (dev and staging), 50–70% of that | about $3,500–12,000 |
| Shared accounts (CI, registry, signing, log archive) | $1,000–3,000 |

Phase 1 needs non-production and shared accounts only: **about $4,500–15,000 a month** if left running. Creating the cell for the drill and removing it afterwards costs less, but the 30-day audit verifier run for gate 7 needs its environment up for 30 days.

**Recommendation.** Approve the non-production and shared accounts with a named owner, a monthly cap and budget alerts. Start with one environment (dev), not two. No customer data: synthetic data only.

## 4. Database engine (HLD-O7)

| | RDS for PostgreSQL, Multi-AZ | Aurora PostgreSQL with Global Database |
|---|---|---|
| PostgreSQL 18, our baseline | Yes, since November 2025 [9] | Yes, from 18.3 [10] |
| pgvector for PostgreSQL 18 | 0.8.0 to 0.8.6, by minor version [11] | 0.8.1 or 0.8.2, by minor version [12] |
| Region-loss data loss, our target | 1 hour, by replicated backups (NFR-AVL-04) | Up to 1 minute (NFR-AVL-04) |
| What AWS states | Copies snapshots and transaction logs to the other region as they become ready; no figure given [13] | Replication "typically under a second", not a guarantee [14] |
| Cost | Lower | Adds DR cost (`ESTIMATES.md` §3) |

**Recommendation: RDS, as a Multi-AZ DB instance.** It meets the approved target at lower cost. Use the *instance* form: AWS does not support cross-region backup replication for Multi-AZ DB *clusters* [13]. That replication may do better than hourly copies; the drill should measure it. AWS lists Mumbai and Hyderabad as a supported pair in both directions [13].

**To confirm in the cell:** encrypted cross-region backup replication with our keys, and the custom `psc.cluster_id` parameter the audit batcher needs. *Later (2026-12-27):* RDS very probably refuses that parameter; the audit programs check the database's address, and the batcher logs in with its AWS role (D-28, D-29).

## 5. Independent verifiers

"Independent" means people or a firm outside the delivery team (RELEASE_GATES). They can be colleagues, as long as they did not build the platform.

| Who | Gates | When |
|---|---|---|
| Security tester | 1, 2, 16 | Phase 1 exit |
| AI security specialist | 15 | Phase 1 exit, against a real model |
| SRE and an observer | 22 | The DR drill |
| Penetration tester | 3 | Not needed for Phase 1 exit, which covers only the automated part. Required before any real customer data (ADR-0027) |

**Recommendation.** Look for one firm for gates 1, 2, 3 and 16, and name the drill observer now. Gates 1, 2 and 16 can be reviewed today on local builds and the gate reports; a final sign-off should wait for the cell. Fees are not in `ESTIMATES.md`.

## 6. Unbuilt Phase 1 scope

| Item | Why it matters | Can it start now? |
|---|---|---|
| Retrieval (FR-KNOW-01 to 04) | Gate 1's criterion names vectors, so moving it leaves part of gate 1 unproven. Phase 2 depends on it | **Yes**, locally with a fake embedding model, as increment 1.6b did with a fake language model. The real model (ADR-0006) is needed before quality can be measured, and may change the vector size |
| Metering record model (FR-COM-01) | Phase 1 needs only the records, not billing | Yes, local and small |
| Metrics exporter (ALARMS G-05) | No alarm can work without it | Partly: a local collector now, CloudWatch with the cell. It is a new data egress path and needs your approval (CLAUDE.md §10) |

**Recommendation.** Keep all three in Phase 1 and build them locally while decisions 1 to 3 are open. If you move any of them, record it as a roadmap change; for retrieval, also state that gate 1 is passed without vectors.

## After you decide

1. Record the answers in `APPROVAL_DECISIONS.md`, and update ADR-0014 and ADR-0024 (and ADR-0017 if the choice is India).
2. Write the IaC for one dev cell, without applying it, and have it reviewed.
3. Create the accounts, apply the cell, then run the drill and start the 30-day verifier run.

## Not covered here

- B-01 (licensed standards) and B-02 (qualified reviewers) block Phase 2, not the Phase 1 exit. Both can take a long time to arrange, so start them now.
- The document conflicts K-01, K-02, K-04 and K-05 in the exit review. Decision 2 settles K-03.
- Not checked: Bedrock prices and quotas by region, data-protection law in each geography, and current AWS prices. This brief is not legal advice.

## Sources (read 2026-12-22)

1. AWS, [Regional availability by models](https://docs.aws.amazon.com/bedrock/latest/userguide/models-region-compatibility.html), "Geo" columns
2. AWS, [AWS Regions](https://docs.aws.amazon.com/global-infrastructure/latest/regions/aws-regions.html)
3. AWS, [Inference profiles](https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-support.html)
4. RBI, [FAQ: storage of payment system data](https://www.rbi.org.in/scripts/faqview.aspx?id=130) (read through search results only)
5. [Terraform LICENSE](https://raw.githubusercontent.com/hashicorp/terraform/main/LICENSE)
6. [OpenTofu LICENSE](https://raw.githubusercontent.com/opentofu/opentofu/main/LICENSE)
7. OpenTofu, [State and plan encryption](https://opentofu.org/docs/language/state/encryption/)
8. OpenTofu, [Migration](https://opentofu.org/docs/intro/migration/)
9. AWS, [RDS for PostgreSQL release calendar](https://docs.aws.amazon.com/AmazonRDS/latest/PostgreSQLReleaseNotes/postgresql-release-calendar.html)
10. AWS, [Aurora Global Database support](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/Concepts.Aurora_Fea_Regions_DB-eng.Feature.GlobalDatabase.html)
11. AWS, [RDS for PostgreSQL extensions](https://docs.aws.amazon.com/AmazonRDS/latest/PostgreSQLReleaseNotes/postgresql-extensions.html)
12. AWS, [Aurora PostgreSQL extensions](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraPostgreSQLReleaseNotes/AuroraPostgreSQL.Extensions.html)
13. AWS, [Replicating automated backups to another Region](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_ReplicateBackups.html)
14. AWS, [Aurora global databases](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-global-database.html)
