# D06 — LangGraph Agent and Workflow Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P05-S25, P05-S26 (mandatory workflow), P05-S27, U-01, C-08; ADR-0003, ADR-0020 D-2/D-11, ADR-0025; AR-18, AR-38 |

```mermaid
flowchart TD
    START["Onboarding and standard selection - Core"]
    subgraph G1["Graph 1 - Discovery"]
        DISC["Customer Discovery agent"]
        ARCH["Architecture Intelligence agent"]
        PROF["Customer Environment Profile"]
    end
    CONF{"Profile confirmed? - interrupt"}
    subgraph G2["Graph 2 - Scoping and Applicability"]
        SCOPE["Scope Determination agent"]
        APP["Requirement Applicability agent"]
    end
    SAPP{"Scope approved? - interrupt"}
    REVS["Revise scope - D-2"]
    NAAPP{"N/A approvals - interrupt, planning continues on pending items"}
    subgraph G3["Graph 3 - Planning and Collection"]
        PLAN["Evidence Planning + Security Test Planning agents"]
        EXIST["Evaluate existing evidence"]
        COLLECT["Evidence Collection agent + Document Preparation agent"]
    end
    TEST{"Additional security testing required?"}
    AUTH{"Testing authorized? - interrupt, two-person"}
    EXEC["Execute approved tests"]
    PEND["Pending test results - D-11"]
    BLOCK["Record blocked or pending test"]
    subgraph G4["Graph 4 - Validation and Gaps"]
        VALID["Evidence Validation agent"]
        CROSS["Cross-Evidence Validation agent"]
    end
    CHANGE{"Scope or applicability changed?"}
    subgraph GV["Verification graph - separate prompts, no shared state"]
        VERIFY["Assessment Verification agent"]
    end
    COVER["Coverage validation - Core, deterministic"]
    GAP["Gap Analysis agent"]
    subgraph G5["Graph 5 - Reporting"]
        REPORT["Compliance Reporting agent - draft report"]
    end
    REM["Remediation agent"]
    REVIEW{"Qualified human review - interrupt"}
    FINAL["Approved readiness report"]
    CONT["Continuous Compliance - Core starts runs on events"]
    START --> DISC --> ARCH --> PROF --> CONF
    CONF -->|No| DISC
    CONF -->|Yes| SCOPE --> SAPP
    SAPP -->|Revise| REVS --> SCOPE
    SAPP -->|Missing facts| DISC
    SAPP -->|Yes| APP --> NAAPP --> PLAN --> EXIST --> COLLECT --> TEST
    TEST -->|Yes| AUTH
    TEST -->|No| VALID
    AUTH -->|Yes| EXEC --> PEND --> VALID
    AUTH -->|No| BLOCK --> VALID
    VALID --> CROSS --> CHANGE
    CHANGE -->|Yes| SCOPE
    CHANGE -->|No| VERIFY --> COVER --> GAP --> REPORT --> REM --> REVIEW
    REVIEW -->|More evidence required| COLLECT
    REVIEW -->|Approved for readiness reporting| FINAL --> CONT
    CONT -->|Material change| DISC
```
