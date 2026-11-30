# D24 — LLM Gateway and Model Provider Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P03-S12, C-01, A-04, M-01; FR-AI-06…09; ADR-0004, ADR-0024, ADR-0026; AR-21, AR-30 |

```mermaid
flowchart TB
    NODE["Graph node or indexing job"] --> API["Gateway interface<br/>task type, schema, budget key"]
    API --> POL["Policy check<br/>tenant allowed geography, inference-profile types, approved providers"]
    POL --> BUD["Budget + fair share<br/>assessment tokens, tenant cost limit, concurrency semaphore"]
    BUD --> MIN["Minimisation<br/>task-scoped, DLP-cleaned context"]
    MIN --> PT["Prompt template registry, versioned"]
    PT --> ROUTE["Router<br/>pinned model id per release"]
    ROUTE --> BR["Bedrock adapter - ENABLED<br/>chat + embeddings"]
    ROUTE -.-> AN["Anthropic direct adapter - DISABLED"]
    ROUTE -.-> OA["OpenAI adapter - DISABLED"]
    ROUTE -.-> SH["Self-hosted adapter - future"]
    BR --> VPCE["Bedrock VPC endpoint, AI pods only"] --> CL["Claude models: in-region or geographic profile; global denied by default"]
    BR --> RESP["Response"]
    RESP --> SV["Structured output validation<br/>bounded retries"]
    SV --> MET["Usage, cost, latency, model and prompt versions"]
    MET --> NODE
    FB["Fallback only to approved model in same policy"] -.-> ROUTE
```
