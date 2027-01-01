# Product Development Roadmap

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** Durations are planning ranges under the team assumption in `ESTIMATES.md`; they are not commitments. |
| Version | 0.1 · 2026-11-30 |
| Sources | P14-S68 (phases), PRD §8, RELEASE_GATES §3, Checkpoint A (C-04, U-04), SD-01 |

## 0. Order of work since 2026-12-28

The product owner decided that the product runs locally first; AWS work is paused, and what is merged stays. Milestones, each with one plan approval (the phases below keep their scope and exit gates):

| Milestone | Content |
|---|---|
| M0 | Local start with one command, first portal screens |
| M1 | Evidence: upload, scan, accept or reject, requests |
| M2 | Assessment work: requirements, scope, reviews, passkey approvals |
| M3 | Findings and reports |
| M4 | AI assistance (measured with the real model 2026-12-30) |
| M5 | Knowledge search, metering, notifications, administration screens |
| M6 | Automated evidence |
| M7 | Security testing against a local practice target |
| M8 | AWS go-live (paused) |
| M9 | Multi-standard, assessor portal, billing |

These local milestones are not the milestones M1–M9 of §2, which stay the commercial ones.

**Since 2027-01-01 the order of work is the [pilot-first plan](PILOT_PLAN.md).** The backlog with effort is in [`COVERAGE_ASSESSMENT.md`](../review/COVERAGE_ASSESSMENT.md) §7.

**Open after M9** (planned as separate steps): several standards inside one assessment; the other events of FR-CONT-01, automatic reassessment and webhooks; reading a connection after an assessment is completed; laboratory status, partners and resellers, testing credits, feature flags, a payment provider and real invoices; export and retention when a plan ends (FR-COM-04); a mark in each standard that says whether it is invented; signed evidence export (FR-PROV-05), Word reports and official templates; recovery test, SOC 2 and ISO preparation, production.

## 1. Phases

| Phase | Scope (summary) | Duration (range) | Depends on | Exit |
|---|---|---|---|---|
| 0 Planning | This document set | Done (draft) | — | **Checkpoint B approval** |
| 1 Foundation | Tenancy, identity (memberships, step-up, workforce IdP), lifecycle + transition service + guardrails, pack registry + SDK CLI + sample pack, rules runtime, untrusted-content pipeline + DLP, retrieval, LangGraph runtime + gateway, audit, observability, CI/CD and signing, minimal reviewer queue, metering model, one regional cell, DR drill | 5–7 months | Checkpoint B; B-03 geography | RELEASE_GATES §3 Phase 1 |
| 2 PCI DSS reference | PCI DSS pack; discovery, architecture, scope, applicability, coverage, evidence planning, manual evidence, validation, verification, gaps, remediation, reports, test *planning*; PCI DSS regression datasets; platform TPSP scope assessment | 5–7 months | **B-01 (licence), B-02 (reviewers)** | Phase 2 gates; first pilot only after ADR-0027 conditions |
| 3 Automated evidence | AWS, Git, Jenkins, scanner imports, document connectors, cross-evidence validation | 3–4 months | Phase 1 | Phase 3 exit |
| 4a Testing — public | Catalogue enablement, tool registry, ownership proofs, two-person authorization, signed jobs, workers, adapters (licence-cleared tools), kill switch | 3–4 months | Phase 2 planning; B-05; HLD-O6; tool licences | Gates 5, 6, 25 |
| 4b Testing — private | Per-tenant testing VPCs, VPN/peering/TGW, overlapping CIDRs | 2–3 months | 4a | Gate 4 |
| 5 Mobile & software packs | PCI MPoC, Secure Software, Secure SLC; mobile integrations; assessor and lab workflows | 6–8 months | B-01, B-02 per pack | Per-pack gates |
| 6 Cryptographic pack | PCI PIN; HSM evidence; key-management assessment | 3–4 months | B-01, B-02 | Per-pack gates |
| 7 Multi-standard & continuous | Common Control Library, cross-standard reuse, continuous collection, drift, event-driven reassessment, webhooks | 4–5 months | B-06 | Phase 7 exit |
| 8 Commercial readiness | Subscriptions, billing, partners, full assessor portal, independent security assessment, DR full test, SOC 2/ISO readiness, production | 3–5 months | All prior for released scope | All applicable gates |

Phases 3, 4a and 5 can overlap with Phase 2 once Phase 1 exits; 6 can overlap with 5. Indicative calendar to a PCI DSS pilot: **10–14 months** after Checkpoint B (Phase 1 + Phase 2), provided B-01 and B-02 are resolved before Phase 2 starts.

## 2. Milestones

| ID | Milestone | Indicative timing after Checkpoint B |
|---|---|---|
| M1 | Phase 1 foundation complete on synthetic tenants; DR drill passed | Month 5–7 |
| M2 | PCI DSS pack published internally (gates 8–14, 26, 27) | Month 10–14 |
| M3 | Platform TPSP scope assessment complete; first pilot approved | Month 10–14 |
| M4 | Automated AWS/Git/Jenkins evidence | Month 9–11 |
| M5 | Authorized public testing | Month 12–15 |
| M6 | MPoC / Secure Software / Secure SLC packs | Month 16–22 |
| M7 | PCI PIN pack | Month 18–24 |
| M8 | Multi-standard and continuous compliance | Month 20–26 |
| M9 | Commercial GA for validated scope | Month 22–30 |

## 3. Critical path and blockers

1. **Checkpoint B approval** → Phase 1 start.
2. **B-03 launch geography** → cell placement, Bedrock model availability (needed early in Phase 1).
3. **B-01 PCI SSC usage rights** and **B-02 qualified reviewers** → Phase 2 cannot complete without them; Phases 5–6 likewise per pack.
4. **B-05 legal templates** and **AWS penetration-testing policy** → Phase 4a.
5. **B-06 Common Control Library source** → Phase 7.

Early commercial release of independently validated capabilities is allowed (P14-S68); unvalidated packs are never advertised as production-ready.
