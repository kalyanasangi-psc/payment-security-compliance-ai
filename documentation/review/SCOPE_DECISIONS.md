# Scope Decisions Log

| Field | Value |
|---|---|
| Status | Decisions recorded from the product owner. Each entry states its source. |
| Version | 0.2 · 2026-11-30 |
| Rule | Scope changes are recorded here and carried into the PRD, RTM and roadmap so that no requirement is silently omitted (CLAUDE.md §2, §5). |

## SD-01 — PCI TSP and PCI 3DS Core excluded from scope

| Field | Value |
|---|---|
| Date | 2026-11-30 |
| Decided by | Product owner (instruction in the Claude Code session: "exclude pci-tsp and pci-3ds-core from the scope") |
| Decision | PCI TSP and PCI 3DS Core standard packs are **out of scope**. In-scope packs: PCI DSS (reference pack), PCI MPoC, PCI PIN, PCI Secure SLC, PCI Secure Software. |
| Not changed | The Compliance Pack Framework/SDK stays standard-agnostic (§7). No design choice may prevent adding TSP or 3DS Core later as ordinary packs. |
| Roadmap effect | Phase 6 "Cryptographic and Authentication Security Packs" now covers PCI PIN only. Effort and cost estimates exclude TSP and 3DS Core. |
| Open point | Permanent exclusion or deferral to a later release? Recorded as **deferred, no target release** until stated. |
| Applied to | `CLAUDE.md` §4, §12; master requirements via SD-02; `architecture/REFERENCE_ARCHITECTURE.md` (pack diagram, pack table, roadmap phase 6). All on 2026-11-30, owner approved. |

## SD-02 — Master requirements revised to version 1.2

| Field | Value |
|---|---|
| Date | 2026-11-30 |
| Decided by | Product owner (instruction in the Claude Code session: "remove TSP and 3DS core requirement from master requirements document") |
| Change | New baseline `requirements/MASTER_PRODUCT_REQUIREMENTS_V1.2.md`. `MASTER_PRODUCT_REQUIREMENTS_V1.1.md` is retained unchanged as the previous baseline. |
| Inventory | `requirements/REQUIREMENT_INVENTORY.csv` regenerated from v1.2 (2,490 statements). The v1.1 inventory is kept as `REQUIREMENT_INVENTORY_V1.1.csv`. |
| ID mapping | `requirements/REQUIREMENT_ID_MAP_V1.1_TO_V1.2.csv` (tool: `tools/requirements/map_ids.pl`): 2,397 same, 87 renumbered, 5 modified, 44 removed, 1 added. The 39 IDs cited in `review/*.md` are all unchanged. |

### Edits made in v1.2 (v1.1 IDs)

| v1.1 ID(s) | Location | Edit |
|---|---|---|
| P02-S05-109 … P02-S05-144 | §5.6 PCI TSP Pack, §5.7 PCI 3DS Pack | Subsections removed. Remaining subsections keep their numbers (5.8 onward), so §5.6 and §5.7 are intentionally vacant. |
| P02-S05-001 → P02-S05-001 | §5 intro | "seven packs" → "five packs" |
| — (diagram) | §9 platform diagram | `PCI TSP` and `PCI 3DS Core` nodes removed |
| P04-S18-028 → P04-S18-028 | §18 Security Test Planning Engine | TSP and 3DS removed from the list of standards |
| P10-S55-005 | §55 Assessor portal | "3DS assessors" removed |
| P13-S63-025, P13-S63-026 | §63 Development roles | TSP and 3DS pack developer roles removed; list renumbered 1–22 |
| — (code block) | §64 Repository structure | `pci-tsp/` and `pci-3ds/` removed |
| P14-S68-001 → P14-S68-001 | §68 intro | "seven initial packs" → "five initial packs" |
| P14-S68-072, P14-S68-073, P14-S68-077 | §68 Phase 6 | PCI TSP, PCI 3DS Core and "Tokenization security assessment" removed |
| P14-S68-102 → P14-S68-099 | §68 Phase 8 | "all seven packs" → "all five packs" |
| P18-S77-006, P18-S77-007 | §77 Final objective | PCI TSP and PCI 3DS Core removed |
| P00-S00-011 (new) | Header table | "Document Version 1.2" row added |

### Deliberately kept

| v1.1 ID | Text | Reason |
|---|---|---|
| P01-S03-013, P01-S03-016 | Target customers: "Token Service Providers", "3DS solution providers" | These organisations still need PCI DSS and other in-scope standards. Only the TSP/3DS **packs** are out of scope. Remove on request. |
| — | §4 "EMVCo", "Payment tokenization integrations" (future extensibility list), "Tokenization Security Analyzer", "Payment tokenization" (technical intelligence) | Tokenization analysis is used for PCI DSS scoping and is not TSP-specific. EMVCo is a separate future functional-certification item. |
