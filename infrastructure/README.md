# Infrastructure (increment 1.7 L6: layout and contracts)

| | |
|---|---|
| Status | **Design document. No IaC code yet.** HCL may now be written: OpenTofu is approved, with its CLI for local `fmt` and `validate` only (ADR-0014, D-22, 2026-12-22). Nothing is planned or applied until the AWS accounts are approved |
| Tool | **OpenTofu** (D-22). The layout, contracts and rules below use only features Terraform supports too (ADR-0014) |
| Open inputs | Exact primary, DR and third regions (Europe first, D-21; proposal in ADR-0024 rev 3), AWS accounts and budget (PO question 4), HLD-O7 (RDS or Aurora Global). Decided: workload CA is AWS Private CA in general-purpose mode with complete CRLs (ADR-0018 amendment 2) |
| Sources | HLD §7, ADR-0008, ADR-0010, ADR-0011, ADR-0012, ADR-0013, ADR-0014, ADR-0021, ADR-0023, ADR-0024, ADR-0030, `.claude/rules/infrastructure.md` |

## 1. What exists here already

| Path | Increment | What |
|---|---|---|
| `policies/kms/` | 1.7 L3 | KMS key policy templates, the tenant-key guard SCP, and their linter (`make infra-check`) |
| `k8s/` | 1.7 L2 | Core-cluster namespaces and NetworkPolicies, and their flow linter |

Both use `${name}` placeholders that the IaC fills; the linters check the templates.

## 2. Planned layout

```
infrastructure/
  README.md                  this document
  policies/                  reviewed policy data (KMS now; SCPs, IAM boundaries, endpoint policies later)
  k8s/                       cluster manifests applied after the cluster exists
  modules/                   reusable modules, no provider configuration, no state
    network/                 VPC (3 AZ), subnets per group (alb, app, parser, endpoint, db-business, db-checkpoint), VPC endpoints, Network Firewall, NAT
    eks/                     cluster, node group per unit with taints, VPC CNI (network policy, POD_SECURITY_GROUP_ENFORCING_MODE=standard), Pod Identity associations
    data/                    business and checkpoint databases (separate instances and security groups, ADR-0021 rev 2), parameter groups with role defaults
    kms/                     tenant-key provisioning role, cell, quarantine and signing keys from policies/kms
    s3-evidence/             quarantine and intermediate (unversioned, 24 h), evidence (tenant keys, replication to DR)
    sqs/                     queues with dead-letter queues and message binding (1.5c-2)
    edge/                    ALB (target type ip) with customer and admin listeners, WAF (ADR-0011)
    identity/                Cognito pool and IdP registration from configuration (ADR-0024 §5)
    observability/           ADOT collector, log groups, alarms from documentation/operations/ALARMS.md
    detection/               organisation CloudTrail, Config recorder and rules, GuardDuty, Security Hub, VPC Flow Logs, Route 53 Resolver query logging / DNS Firewall (TM-60)
    log-archive/             Object Lock bucket for audit anchors and logs (ADR-0017)
    egress/                  Network Firewall policy, SSRF-safe egress proxy (ADR-0021 §3, ADR-0023)
    parser/                  Fargate parser task definition and its isolated network (ADR-0010)
    registry/                ECR repositories with replication to the DR region and signed-image admission inputs
    portal/                  CloudFront and S3 for the static portal (ADR-0021 §4)
    internal-ca/             AWS Private CA (general-purpose mode, complete CRL; ADR-0018 amendment 2), cert-manager issuer, CRL copy to the pods
    testing-account/         job, control and results-quarantine resources; worker manager; no route to core (ADR-0012)
    org-guardrails/          SCPs (tenant-key guard, log deletion, Bedrock invocation logging off), Config rules
  onboarding/                customer onboarding role templates as CloudFormation (ADR-0014; no IaC licence question)
  live/                      one root per account and region; the only place with providers and state
    management/              organisation, SCP attachment, delegated administrators (or a delegated policy-admin account)
    state/                   the state account: state buckets (primary and DR region) and lock tables
    shared/                  CI, pack signing, global tenant directory
    log-archive/             log-archive account
    <cell>/<region>/core/    e.g. cell-1/<primary-region>/core
    <cell>/<region>/testing/
    <cell>/<dr-region>/core/ DR cell (applied in the drill and on real region loss)
```

No real account ids, regions or CIDRs are committed until the exact regions (B-03) and the account approval are
recorded. `live/` holds only variable files, which are reviewed like code.

## 3. Variable contracts (what each root must provide)

| Variable | Meaning | Used by |
|---|---|---|
| `geography`, `region`, `dr_region` | Cell placement (ADR-0024 §1–2); `dr_region` in the same geography | all; `policies/kms` (`${region}`, `${dr_region}`) |
| `core_account_id`, `testing_account_id`, `ci_account_id`, `pack_signing_account_id` | Account ids per HLD §7 | `policies/kms` principals |
| `vpc_cidr`, pod and node CIDRs, and per-zone subnet CIDRs `alb_subnet_cidr_{a,b,c}`, `parser_subnet_cidr_*`, `endpoint_subnet_cidr_*`, `business_db_subnet_cidr_*`, `checkpoint_db_subnet_cidr_*` | Network plan; groups must be disjoint and must not overlap pod or node ranges | `k8s/network-policies` |
| `database_engine` | `rds` or `aurora-global` (HLD-O7) | `data`, DR runbook |
| `psc_cluster_id` | Per-cluster identity, set as the custom server parameter `psc.cluster_id` in each database cluster's parameter group; the audit batcher refuses to batch unless it equals the current epoch's target cluster (ADR-0017 amendment 2) | `data` |
| `db_session_limits` | Role defaults matching Core's `psc.db.*` / `psc.admin.db.*` (1.7 L1): `statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout` and a transaction-age limit for every role, including `psc_owner` (migrations: `lock_timeout`), `psc_pack_admin`, `psc_audit`, `psc_audit_verifier` and `psc_events` (V22: the outbox relay's role; Core's `psc.events.db.*` defaults 30 s / 5 s / 30 s; LOGIN, no table privileges, EXECUTE on the relay and queue definers only, granted by migration V22, which needs the role to exist first), and `psc_provenance_verifier` (V24, gate 7: LOGIN, no table privileges, EXECUTE on `evidence_provenance_facts` only; 60 s statements, and the command bounds its transaction to 10 min). V24 also needs `psc_provenance_reader`: NOLOGIN, no elevated attribute, USAGE on schema `psc`, and its only member `psc_owner` granted exactly `GRANT psc_provenance_reader TO psc_owner WITH INHERIT FALSE, SET TRUE` (an inheriting grant would let every `psc_owner` definer read all tenants' evidence metadata; V24 refuses to run if it finds one). Also `max_prepared_transactions = 0`, and PUBLIC execute revoked on the advisory-lock functions (ADR-0017 amendment 1) | `data` |
| Signing-key variables (`admin_role_arn`, `signer_role_arn`, `signing_algorithm`) | Per key, from `policies/kms/manifest.json` | `kms` |
| `tenant_id` | **Runtime only**: filled by the tenant-key provisioner, never by IaC, and validated as a UUID | provisioning |
| `internal_ca` | Issuer of mTLS certificates and the CRL publication path read by `PSC_PIPELINE_CRL` / `PSC_TOOLS_CRL` (1.7 L4; general-purpose Private CA, ADR-0018 amendment 2) | `eks`, deployments |
| `alarm_topics` | SNS topics per severity | `observability` |

Every variable gets a type and validation rules (CIDR syntax, 12-digit account ids, region in the
geography, disjoint subnet groups), so a wrong value fails at plan time.

## 4. Rules for the IaC code (when it is written)

1. **Compatible with both tools.** Use only language features both support at the pinned versions;
   CI runs `fmt -check` and `validate` with the chosen tool, and plans are reviewed in CI
   (ADR-0014). Provider versions are pinned, and the provider lock file is committed once the tool
   is chosen. The lock file is tool-specific, because the provider registry addresses differ.
2. **State.** One state per `live/` root, in a dedicated **state account** (not the log-archive or
   pack-signing account).
   - **Storage.** Encrypted S3 buckets (KMS) with versioning and locking. The DR-region roots keep
     their state in a **DR-region bucket**, so a region loss does not take away the state needed to
     rebuild. Locking behaviour on failover is written down and exercised in the DR drill.
   - **Never elsewhere.** No local state, and no state in the repository.
   - **Roles.** Each root has a deploy role (read/write on its state) and a read-only **plan role**
     (state read, no write) for CI plan reviews and the drift job.
3. **No secrets** in variables, state outputs or plans.
   - Database passwords and keys are created by AWS (managed master passwords, KMS) and read at
     runtime (Secrets Manager / Pod Identity).
   - Resources that write secrets to state are forbidden: generated passwords, private keys,
     access keys, secret versions, client secrets.
   - CI scans the plan JSON for them.
4. **Policies come from `policies/`.** Key policies, SCPs and endpoint policies are rendered from
   the reviewed templates there, never written inline, so the linters keep covering them.
   - The rendered output is checked in the deploy pipeline (rendered CIDRs and ARNs; see the L2 and
     L3 READMEs).
   - IAM policy variables inside templates are escaped (`$${aws:...}`), so template rendering
     leaves them alone. The linters reject unknown `${}` names.
5. **Tag everything** (`.claude/rules/infrastructure.md`): `psc:cell`, `psc:unit`, `psc:env`.
   - `psc:key-class` goes on keys explicitly; the SCP depends on it.
   - Never put `psc:key-class` in default tags.
   - Tenant keys are created and tagged by the runtime provisioner, not by IaC.
6. **Least privilege.**
   - No wildcard principals, and one deploy role per root.
   - Testing accounts have no route to core (ADR-0012).
   - The worker manager creates and reads back a security group per job before `RunTask`
     (ADR-0012 §7). IaC locks down the default VPC security group.
7. **Destruction.** A lifecycle guard on databases, evidence buckets, KMS keys, Cognito pools and
   the log archive. The client enforces it, so it can be bypassed; it is backed by AWS-side
   protections:
   - RDS deletion protection;
   - Cognito user-pool deletion protection (losing the pool is irreversible for local users);
   - Object Lock or bucket-policy delete denies;
   - the SCPs.

   Tenant-key deletion goes through the offboarding workflow, never IaC. Drill-restored DR
   resources are removed only through the approved teardown procedure (DR runbook §5.11).
8. **Drift.** A scheduled plan, run with the read-only plan role, reports drift. Drift on a guarded
   resource raises alarm C-09 (`documentation/operations/ALARMS.md`).

## 5. Order of work once the inputs arrive

1. Accounts, the management root and organisation guardrails, the state account (Q4, ADR-0014),
   and `detection` and `log-archive`, so detection and alarms exist before any data does.
2. `network`, `egress` and `eks` for the dev cell; reachability gate (L2 assumptions).
3. `kms` and `data` (L3 decisions; L1 role defaults); `s3-evidence` and `sqs` (1.5c-2 AWS).
4. `internal-ca`, `registry`, `parser`, `edge`, `portal`, `identity` and `observability` (alarms
   from `ALARMS.md`).
5. `testing-account`.
6. DR region and the gate 22 drill (`documentation/operations/DR_DRILL_RUNBOOK.md`).
