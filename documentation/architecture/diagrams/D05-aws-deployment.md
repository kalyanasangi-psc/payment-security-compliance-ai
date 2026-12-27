# D05 — AWS Physical Deployment Architecture (one regional cell)

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P03-S11, P08-S43, P08-S44; ADR-0008, ADR-0010, ADR-0011, ADR-0012, ADR-0021, ADR-0024; region TBD (B-03) |

```mermaid
flowchart TB
    USR["Users"] --> CF["CloudFront static portal"]
    USR --> WAF["AWS WAF"]
    OPS["Operators"] --> WAFA["WAF admin rules"]
    DIR["Global tenant directory<br/>tenant to cell, no content"]
    WAF --> ALB["ALB customer listener"]
    WAFA --> ALBA["ALB admin listener"]
    subgraph PROD["Cell production account"]
        subgraph VPC["Core VPC, 3 AZ"]
            ALB --> EKS
            ALBA --> EKS
            subgraph EKS["EKS - node group per unit, default-deny NetworkPolicy"]
                NCORE["Core"]
                NAI["AI"]
                NEV["Evidence + DLP"]
                NTC["Testing control"]
                NCOL["Collectors - egress tier"]
            end
            RDS[("RDS for PostgreSQL, Multi-AZ<br/>business DB instance")]
            CKDB[("Checkpoint DB instance<br/>own SG, AI pods only")]
            VPCE["VPC endpoints: S3, SQS, ECS, KMS, Secrets, Bedrock, Logs"]
            NFW["Network Firewall, per-workload allowlist"]
            PROXY["SSRF-safe egress proxy"]
        end
        subgraph PVPC["Parser VPC, 3 AZ, no internet, own DNS allowlist"]
            PARSE["Fargate parser tasks<br/>no role"]
            PEP["Endpoints: S3 (2 buckets, image layers), ECR (1 image)"]
        end
        S3Q[("S3 quarantine + intermediate<br/>unversioned, 24 h")]
        S3E[("S3 evidence, tenant MRK keys")]
        KMS["KMS multi-region tenant keys"]
        SM["Secrets Manager connector secrets"]
        SQS[("SQS + DLQs")]
        COG["Cognito customer pool"]
        EB["EventBridge break-glass rule"]
    end
    subgraph TEST["Cell testing account"]
        TQ[("Job + control queues")]
        WMG["Worker manager"]
        FG["Fargate worker tasks, no task role<br/>SG to own proxy only"]
        PXY["Per-job egress proxy tasks<br/>SG to pinned targets only"]
        BG["Break-glass Lambda"]
        EC2["Ephemeral EC2 per job, IMDSv2"]
        TFW["Network Firewall + DNS Firewall, static IPs"]
        RQ[("Results quarantine")]
        TVPC["Per-tenant testing VPCs, Phase 4b"]
    end
    subgraph SHARED["Shared accounts"]
        CI["CI: Jenkins + ECR"]
        SIGN["Pack-signing service"]
        LOG["Log archive + audit anchors, Object Lock"]
        WF["Workforce IdP"]
    end
    NCORE --> RDS
    NAI --> CKDB
    NCORE --> S3E
    NEV --> S3E
    PARSE --> PEP --> S3Q
    NCOL --> PROXY --> NFW
    NCORE --> TQ
    EB --> BG
    TQ --> WMG --> FG
    WMG --> EC2
    FG --> PXY --> TFW --> INET["Authorized public targets"]
    FG --> RQ
    TVPC --> VPN["VPN / peering / TGW to customer"]
    NAI --> VPCE --> BED["Amazon Bedrock"]
    CI --> EKS
    EKS --> LOG
    S3E -.->|"replication to DR region"| DR["DR region, same geography"]
    RDS -.->|"replicated backups"| DR
    CKDB -.->|"replicated backups"| DR
```
