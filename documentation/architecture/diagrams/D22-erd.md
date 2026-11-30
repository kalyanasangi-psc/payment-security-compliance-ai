# D22 — Database Entity Relationship Diagram (logical, summary)

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P12-S59 (all 52 entities shown, plus MEMBERSHIP, RULES_RUNTIME_VERSION and PACK_ADVISORY from ADR-0009 and ADR-0025), P06-S33; detailed model at Step 5 (DATA_MODEL.md) |

```mermaid
erDiagram
    TENANT ||--o{ ORGANIZATION : has
    TENANT ||--o{ USER : has
    USER ||--o{ MEMBERSHIP : holds
    TENANT ||--o{ MEMBERSHIP : grants
    USER }o--o{ ROLE : granted
    ORGANIZATION ||--o{ PRODUCT : owns
    PRODUCT ||--o{ ENVIRONMENT : deploys
    ENVIRONMENT ||--o{ ARCHITECTURE_VERSION : versions
    ARCHITECTURE_VERSION ||--o{ COMPONENT : contains
    COMPONENT ||--o{ COMPONENT_RELATIONSHIP : source
    ARCHITECTURE_VERSION ||--o{ PAYMENT_DATA_FLOW : contains
    ARCHITECTURE_VERSION ||--o{ TRUST_BOUNDARY : contains
    ENVIRONMENT ||--o{ CUSTOMER_FACT : describes
    COMPLIANCE_STANDARD ||--o{ COMPLIANCE_PACK : implemented_by
    COMPLIANCE_PACK ||--o{ PACK_VERSION : versions
    PACK_VERSION ||--o{ REQUIREMENT : defines
    REQUIREMENT ||--o{ TESTING_PROCEDURE : has
    RULE ||--o{ RULE_VERSION : versions
    PACK_VERSION ||--o{ RULE_VERSION : contains
    RULES_RUNTIME_VERSION ||--o{ ASSESSMENT_VERSION : pinned_by
    PACK_VERSION ||--o{ PACK_ADVISORY : flagged_by
    COMMON_CONTROL ||--o{ REQUIREMENT_MAPPING : maps
    REQUIREMENT ||--o{ REQUIREMENT_MAPPING : mapped
    ENVIRONMENT ||--o{ ASSESSMENT : assessed
    ASSESSMENT ||--o{ ASSESSMENT_VERSION : versions
    PACK_VERSION ||--o{ ASSESSMENT_VERSION : pinned_by
    ASSESSMENT_VERSION ||--o{ SCOPE_DECISION : records
    ASSESSMENT_VERSION ||--o{ APPLICABILITY_DECISION : records
    REQUIREMENT ||--o{ APPLICABILITY_DECISION : about
    ASSESSMENT_VERSION ||--o{ EVIDENCE_REQUIREMENT : needs
    EVIDENCE_RECORD ||--o{ EVIDENCE_VERSION : versions
    EVIDENCE_VERSION ||--|| EVIDENCE_PROVENANCE : has
    EVIDENCE_REQUIREMENT ||--o{ EVIDENCE_MAPPING : satisfied_by
    EVIDENCE_VERSION ||--o{ EVIDENCE_MAPPING : supports
    ASSESSMENT_VERSION ||--o{ EVIDENCE_COLLECTION_JOB : runs
    SECURITY_TEST_DEFINITION ||--o{ SECURITY_TEST_PLAN : planned_in
    ASSESSMENT_VERSION ||--o{ SECURITY_TEST_PLAN : has
    SECURITY_TEST_PLAN ||--o{ SECURITY_TEST_AUTHORIZATION : authorized_by
    SECURITY_TEST_PLAN ||--o{ SECURITY_TEST_JOB : executes
    SECURITY_TOOL ||--o{ SECURITY_TEST_JOB : used_by
    SECURITY_TEST_JOB ||--o{ SECURITY_TEST_RESULT : produces
    SECURITY_TEST_RESULT ||--o{ SECURITY_FINDING : yields
    ASSESSMENT_VERSION ||--o{ COMPLIANCE_FINDING : produces
    COMPLIANCE_FINDING ||--o{ VERIFICATION_RESULT : verified_by
    COMPLIANCE_FINDING ||--o{ REMEDIATION : tracked_by
    ASSESSMENT_VERSION ||--o{ HUMAN_REVIEW : reviewed_in
    HUMAN_REVIEW ||--o{ APPROVAL : results_in
    ASSESSMENT_VERSION ||--o{ REPORT : publishes
    KNOWLEDGE_DOCUMENT }o--o{ PACK_VERSION : sources
    ASSESSMENT_VERSION }o--|| WORKFLOW_VERSION : runs_on
    ASSESSMENT_VERSION }o--o{ PROMPT_VERSION : used
    ASSESSMENT_VERSION }o--o{ MODEL_CONFIGURATION : used
    TENANT ||--o{ AUDIT_EVENT : logs
    TENANT ||--o{ SUBSCRIPTION : buys
    SUBSCRIPTION ||--o{ ENTITLEMENT : grants
    TENANT ||--o{ USAGE_RECORD : meters
```
