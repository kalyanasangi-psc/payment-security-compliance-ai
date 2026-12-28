# Infrastructure (increment 1.7 L6: layout and contracts)

| | |
|---|---|
| Status | **Design, with the first modules written.** The modules in the table below exist; nothing has been planned or applied against AWS, and nothing is until the accounts are approved. OpenTofu runs locally and in CI without AWS access: `fmt`, `validate` and mocked tests (ADR-0014, D-22) |
| Tool | **OpenTofu** (D-22). The layout, contracts and rules below use only features Terraform supports too (ADR-0014) |
| Open inputs | Exact primary, DR and third regions (Europe first, D-21; proposal in ADR-0024 rev 3), AWS accounts and budget (PO question 4). Decided: RDS Multi-AZ (HLD-O7, D-28); workload CA is AWS Private CA in general-purpose mode with complete CRLs (ADR-0018 amendment 2) |
| Sources | HLD §7, ADR-0008, ADR-0010, ADR-0011, ADR-0012, ADR-0013, ADR-0014, ADR-0021, ADR-0023, ADR-0024, ADR-0030, `.claude/rules/infrastructure.md` |

## 1. What exists here already

| Path | Increment | What |
|---|---|---|
| `policies/kms/` | 1.7 L3 | KMS key policy templates, the tenant-key guard SCP, and their linter (`make infra-check`) |
| `k8s/` | 1.7 L2 | Core-cluster namespaces and NetworkPolicies, and their flow linter |
| `policies/geographies.json` | 1.7 I1 | Regions a cell may use, per approved geography (ADR-0024 rev 3) |
| `modules/network/` | 1.7 I1 | VPC, subnet groups, route tables and interface endpoints, with mocked tests |
| `policies/database/` | 1.7 I1 | Settings of the databases, tried on a real PostgreSQL (`make db-settings-check`) |
| `modules/data/` | 1.7 I1 | The business and the checkpoint database, with their security groups and logs |
| `modules/audit-batcher/` | 1.7 I1 | The audit batcher's role, which is also its login to the business database (ADR-0017 amendment 6) |
| `modules/data-copy/` | 1.7 I1 | Their backups in the cell's second region |
| `modules/kms/` | 1.7 I1 | The cell's service and signing keys, from `policies/kms`; no tenant keys |
| `policies/s3/` | 1.7 I1 | Bucket policies of the evidence pipeline, and their linter (`make infra-check`) |
| `modules/s3-evidence/` | 1.7 I1 | The quarantine, intermediate and evidence buckets, from `policies/s3` |
| `policies/sqs/` | 1.7 I1 | Queue policies of the evidence pipeline, and their linter (`make infra-check`) |
| `modules/sqs/` | 1.7 I1 | The scan, parse and DLP queues with their dead-letter queues, from `policies/sqs` |
| `policies/iam/`, `policies/endpoints/` | 1.7 I1 | Roles and endpoint policies of the parser tasks, and their linter (`make infra-check`). Other roles and endpoints follow |
| `modules/parser/` | 1.7 I1 | Network, cluster, task definition and roles of the isolated parser tasks |
| `policies/ecr/` | 1.7 I1 | Repository policies of the container registry, and their linter (`make infra-check`) |
| `modules/registry/` | 1.7 I1 | The image repositories in the CI account and their copies in other regions |
| `policies/scp/` | 1.7 I1 | The organisation rules (SCPs), and their linter (`make infra-check`) |
| `modules/org-guardrails/` | 1.7 I1 | Attaches these SCPs and the tenant-key guard from the management account |
| `policies/log-archive/` | 1.7 I1 | Bucket policies of the log archive, and their linter (`make infra-check`) |
| `modules/audit-anchors/` | 1.7 I1 | The locked bucket for one cell's audit anchors |
| `modules/trail-archive/` | 1.7 I1 | The locked bucket for the organisation's CloudTrail record |
| `policies/detection/` | 1.7 I1 | The alarms on CloudTrail and the policies of the trail, and their linter (`make infra-check`) |
| `modules/org-trail/` | 1.7 I1 | The organisation's trail, its log group and the alarms on it |
| `modules/org-detection/` | 1.7 I1 | Names the security account as administrator of GuardDuty and Security Hub, sets Security Hub's plan without charge, and refuses the use of our data for AWS's AI services |
| `modules/guardduty/` | 1.7 I1 | GuardDuty for every account and region, and the alarm on its findings |
| `modules/security-hub/` | 1.7 I1 | Security Hub's checks for every account in the regions we use, and the alarm on critical failures |

`make iac-check` runs the code rules (`ci-cd/scripts/iac_lint.py`), `fmt`, `validate` and the tests with an
empty environment and a mocked provider, so it has no AWS credentials to use.

`policies/kms/` and `k8s/` use `${name}` placeholders that the IaC fills; their linters check the templates.

## 2. Planned layout

```
infrastructure/
  README.md                  this document
  policies/                  reviewed policy data (KMS, S3, SQS, ECR, the parser's roles and endpoints, SCPs now; IAM boundaries, the core endpoints' policies later)
  k8s/                       cluster manifests applied after the cluster exists
  modules/                   reusable modules, no provider configuration, no state
    network/                 VPC (3 AZ), subnets per group (alb, app, endpoint, db-business, db-checkpoint), VPC endpoints
    eks/                     cluster, node group per unit with taints, VPC CNI (network policy, POD_SECURITY_GROUP_ENFORCING_MODE=standard), Pod Identity associations
    audit-batcher/           role of the audit batcher (ADR-0017 amendment 6); needs `data`, `audit-anchors` and `eks`
    data/                    business and checkpoint databases (separate instances and security groups, ADR-0021 rev 2)
    data-copy/               their backups in the second region (ADR-0024 rev 5); state in that region
    kms/                     tenant-key provisioning role, cell, quarantine and signing keys from policies/kms
    s3-evidence/             quarantine and intermediate (unversioned, short-lived), evidence (tenant keys); no replication yet (ADR-0024 rev 4)
    sqs/                     the pipeline's queues with dead-letter queues, and the quarantine bucket's events
    edge/                    ALB (target type ip) with customer and admin listeners, WAF (ADR-0011)
    identity/                Cognito pool and IdP registration from configuration (ADR-0024 §5)
    observability/           ADOT collector, log groups, alarms from documentation/operations/ALARMS.md
    org-trail/               organisation CloudTrail, its log group and the alarms on it (ADR-0013 amendment 2)
    org-detection/           administrator of GuardDuty and Security Hub, Security Hub's plan and the AI opt-out, in the management account (ADR-0013 amendments 3 and 4)
    guardduty/               GuardDuty for all accounts and regions, and its alarm, in the security account
    security-hub/            Security Hub's checks for all accounts, and its alarm, in the security account (ADR-0013 amendment 4)
    detection/               checks of our own (S-07, S-12), VPC Flow Logs, Route 53 Resolver query logging / DNS Firewall (TM-60)
    audit-anchors/           locked bucket for one cell's audit anchors (ADR-0017 amendment 4)
    trail-archive/           locked bucket for the organisation's CloudTrail record (ADR-0017 amendment 4); platform logs follow with observability
    egress/                  Network Firewall policy, SSRF-safe egress proxy (ADR-0021 §3, ADR-0023)
    parser/                  Fargate parser tasks: own VPC, cluster, task definition, launcher and execution roles (ADR-0010 amendment 13)
    registry/                ECR repositories in the CI account, applied once per region: home and copies (ADR-0015 amendment 3)
    portal/                  CloudFront and S3 for the static portal (ADR-0021 §4)
    internal-ca/             AWS Private CA (general-purpose mode, complete CRL; ADR-0018 amendment 2), cert-manager issuer, CRL copy to the pods
    testing-account/         job, control and results-quarantine resources; worker manager; no route to core (ADR-0012)
    org-guardrails/          SCPs now (ADR-0014 amendment 1): log deletion, detection, Bedrock, tenant-key guard, backups, log archive, CI account
  onboarding/                customer onboarding role templates as CloudFormation (ADR-0014; no IaC licence question)
  live/                      one root per account and region, plus the `kms` roots; the only place with providers and state
    management/              organisation, SCP attachment (`org-guardrails` accepts no delegated account), delegated administrators
    management/trail/        the organisation's trail and its alarms, in the trail's home region
    management/detection/    `org-detection`
    security/guardduty/      `guardduty`, in the security account
    security/security-hub/   `security-hub`, in the security account
    state/                   the state account: state buckets (primary and DR region) and lock tables
    shared/                  CI, pack signing, global tenant directory
    shared/registry/<region>/   the container registry: one root per region, copies first
    log-archive/trail/       log-archive account: the CloudTrail bucket, in the third region
    log-archive/<cell>-<env>/   log-archive account: the anchor bucket of one cell; its `current_epoch` blocks writes after a restore
    <cell>/<region>/core/    e.g. cell-1/<primary-region>/core
    <cell>/<region>/testing/
    <cell>/<region>/kms-core/, kms-testing/    that account's service and signing keys, applied by its psc-key-admin (D-23)
    <cell>/<dr-region>/kms-core/, kms-testing/ the DR region's own keys, created and published in advance
    shared/kms-ci/, shared/kms-pack-signing/   one key set for all cells, in one home region (D-23)
    <cell>/<dr-region>/core/ DR cell (applied in the drill and on real region loss)
```

No real account ids, regions or CIDRs are committed until the exact regions (B-03) and the account approval are
recorded. `live/` holds the roots: providers, state configuration and
the inputs of the modules, reviewed like code.

## 3. Variable contracts (what each root must provide)

| Variable | Meaning | Used by |
|---|---|---|
| `geography`, `region`, `dr_region` | Cell placement (ADR-0024 §1–2); `dr_region` in the same geography | all; `policies/kms` (`${region}`, `${dr_region}`) |
| `core_account_id`, `testing_account_id`, `ci_account_id`, `pack_signing_account_id` | Account ids per HLD §7 | `policies/kms` principals |
| `vpc_cidr`, `service_cidr` (Kubernetes services), app subnets (nodes and pods share them), and per-zone subnet CIDRs `alb_subnet_cidr_{a,b,c}`, `endpoint_subnet_cidr_*`, `business_db_subnet_cidr_*`, `checkpoint_db_subnet_cidr_*` | Network plan; groups must be disjoint and must not overlap pod or node ranges | `k8s/network-policies` |
| Database identity | **Not `psc.cluster_id`:** RDS very probably refuses it. The address in the server's certificate and AWS's resource ID take its place (ADR-0017 amendment 6) | `data` (`addresses`, `resource_ids`), `audit-batcher` (`database_resource_id`) |
| `db_session_limits` | **Not in `data`:** needs a connection, so it comes with the job that creates the roles. Role defaults matching Core's `psc.db.*` / `psc.admin.db.*` (1.7 L1): `statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout` and a transaction-age limit for every role, including `psc_owner` (migrations: `lock_timeout`), `psc_pack_admin`, `psc_audit`, `psc_audit_verifier` and `psc_events` (V22: the outbox relay's role; Core's `psc.events.db.*` defaults 30 s / 5 s / 30 s; LOGIN, no table privileges, EXECUTE on the relay and queue definers only, granted by migration V22, which needs the role to exist first), and `psc_provenance_verifier` (V24, gate 7: LOGIN, no table privileges, EXECUTE on `evidence_provenance_facts` only; 60 s statements, and the command bounds its transaction to 10 min). V24 also needs `psc_provenance_reader`: NOLOGIN, no elevated attribute, USAGE on schema `psc`, and its only member `psc_owner` granted exactly `GRANT psc_provenance_reader TO psc_owner WITH INHERIT FALSE, SET TRUE` (an inheriting grant would let every `psc_owner` definer read all tenants' evidence metadata; V24 refuses to run if it finds one). Also `max_prepared_transactions = 0`, and PUBLIC execute revoked on the advisory-lock functions (ADR-0017 amendment 1) | `data` |
| Signing-key variables (`admin_role_arn`, `signer_role_arn`, `signing_algorithm`) | Per key, from `policies/kms/manifest.json` | `kms` |
| `tenant_id` | **Runtime only**: filled by the tenant-key provisioner, never by IaC, and validated as a UUID | provisioning |
| `internal_ca` | Issuer of mTLS certificates and the CRL publication path read by `PSC_PIPELINE_CRL` / `PSC_TOOLS_CRL` (1.7 L4; general-purpose Private CA, ADR-0018 amendment 2) | `eks`, deployments |
| `alarm_topics` | SNS topics per severity | `observability` |

Every variable gets a type and validation rules (CIDR syntax, 12-digit account ids, region in the
geography, disjoint subnet groups), so a wrong value fails at plan time.

## 4. Rules for the IaC code

1. **Compatible with both tools.** Use only language features both support at the pinned versions;
   CI runs `fmt -check` and `validate` with the chosen tool, and plans are reviewed in CI
   (ADR-0014), except those of the `kms` roots (§5). Provider versions are pinned, and the provider lock file is committed. The lock file is tool-specific, because the provider registry addresses differ.
2. **State.** One state per `live/` root, in a dedicated **state account** (not the log-archive or
   pack-signing account).
   - **Storage.** Encrypted S3 buckets (KMS) with versioning and locking. The DR-region roots keep
     their state in a **DR-region bucket**, so a region loss does not take away the state needed to
     rebuild. Locking behaviour on failover is written down and exercised in the DR drill.
   - **Never elsewhere.** No local state, and no state in the repository.
   - **Roles.** Each root has a deploy role (read/write on its state) and a read-only **plan role**
     (state read, no write) for CI plan reviews and the drift job. The `kms` roots have neither: only
     that account's `psc-key-admin` reads and writes their state.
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
     leaves them alone. The linters reject unknown `${}` names. Key policies may not use them:
     `modules/kms` treats any `${` left after rendering as an error.
5. **Tag everything** (`.claude/rules/infrastructure.md`): `psc:cell`, `psc:unit`, `psc:env`.
   - `psc:key-class` goes on keys explicitly; the SCP depends on it.
   - Never put `psc:key-class` in default tags.
   - Tenant keys are created and tagged by the runtime provisioner, not by IaC.
6. **Least privilege.**
   - No wildcard principals, and one deploy role per root. The `kms` roots are applied by `psc-key-admin`.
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
   resource raises alarm C-09 (`documentation/operations/ALARMS.md`). KMS keys are not covered; C-11 is (§5).

## 5. The network module, and what is not proven yet

**What it does not create, on purpose**
- No NAT gateway, and no internet route outside the ALB subnets. Workloads have no direct internet route
  until the `egress` module adds the Network Firewall (ADR-0021 §3). DNS stays a way out: the VPC
  resolver answers for public names (THREAT_MODEL TM-60).
- No network ACLs of its own. Every subnet uses AWS's default, which allows everything, so the groups are
  separated by security groups and NetworkPolicy only.
- No rule admitting anyone to the Bedrock endpoint. The `eks` module admits the AI pods only.
- No VPC flow logs. They belong to `detection`, and need this VPC's id. So the log destination exists first
  (§6 step 1), and the flow log itself is added right after the VPC, before any workload.
- No default endpoint policy. The module refuses to plan without a policy for every endpoint, and refuses
  the plain ways to allow everything, or to allow by exclusion. Any non-empty condition passes, so this is a
  crude check: review and a policy linter must judge the content. The policies are still to be written under `policies/`.

**Open design point (security review, 2026-12-22)**
- **Other endpoints.** Whether the cluster also needs `eks`, `acm-pca` or others depends on the `eks` and
  `internal-ca` designs. The endpoint set is fixed in the module, so adding one is a reviewed change.

**What the mocked tests cannot show.** They check the module's logic, not AWS. In the dev account, confirm:
- the endpoint services exist in the chosen region and zones, and S3 private DNS works without a gateway endpoint;
- the cluster's ECR image pulls work through the S3 interface endpoint (AWS documents the gateway endpoint for this);
- subnet sizes fit the pods, given the VPC CNI's address use;
- service quotas, and that the subnets really isolate as intended (reachability gate).

The app subnets admit every pod to the shared endpoints on 443. NetworkPolicy, endpoint policies and
IAM narrow that per workload (`k8s/README.md`).

### The key module

- **Everything comes from `policies/kms/manifest.json`**: which keys exist, in which account, and their policies. The
  module holds no policy text and never creates a tenant key.
- **Who applies it.** `psc-key-admin`, in the account that owns the keys, because the policies let no other role manage
  them. AWS's lockout check stays on. The module refuses credentials of another account or region. It does not check
  the role name; AWS would refuse the wrong role.
- **Rotation of signing keys** (ADR-0030 §3) takes two applies: add a generation and apply; publish its public key;
  then list it as published, make it active and apply again. The module refuses to activate a generation that is not
  listed as published, but it cannot check that it really was.
- **Retired and compromised keys.** List a generation in `disabled`, or a service key in `disabled_service_keys`. A key
  disabled only by hand would be enabled again by the next apply. Export the public key before disabling a signing
  key: KMS may refuse to return it afterwards. Until a retired generation is disabled, its signer can still use it.
- **Fixed at creation.** A key's algorithm cannot change; a different one needs a new key name in the manifest. The
  policies let nobody change tags or descriptions, so treat `cell`, `environment` and the tag format as fixed too.
- **Rendered policies are checked**, not only the templates: `ci-cd/scripts/kms_render_check.py`, with synthetic values.

**Decided 2026-12-24 (D-23)**
1. **Algorithm.** Every signing key in the manifest is P-256 (`ECDSA_SHA_256`), and the linter now fixes that. OBO tokens and
   packs use P-256 since 2026-12-24 (ADR-0018 amendment 3, ADR-0033 amendment 4), with local keys. A signer that calls
   KMS, and converts its DER signatures to 64 bytes, is still to be built.
2. **Rotation status.** The admin of a signing key may read it, because the AWS provider probably asks when it reads a
   key back. We did not find what KMS answers for a signing key; confirm it in the dev account.
3. **Own root.** The keys are applied from a `kms` root of their own, by `psc-key-admin`, never by a deploy role. The
   read-only plan role is in no key policy, so CI plans and the drift job do not cover these keys. Plans are made and
   reviewed with `psc-key-admin` instead.
4. **Shared keys.** The image and pack signing keys exist once for all cells. The module accepts only
   `cell = "shared"` in the CI and pack-signing accounts, and refuses it elsewhere. It cannot see whether a second
   `shared` root exists, in this region or another. Once the regions are decided, record the one home region under
   `policies/` and check against it.

**What detects a changed key: C-11 only** (decided 2026-12-27, ADR-0013 amendment 4). D-23 named AWS Config, but these
policies name neither the account root nor Config's role, so Config can probably not read the keys, and it gets no access.
CloudTrail logs KMS calls whatever the key policy says, as long as the trail does not exclude KMS. It shows the change,
not the resulting state. The check of tenant-key replicas (S-12) still needs a way of its own.

**Also open before the first apply** (security review, 2026-12-24)
- **Restore approvers' keys.** ADR-0017 amendment 2 gives each approver a KMS key, and Core accepts Ed25519 from them.
  They are in no manifest, and D-23 did not cover them. Move them to P-256 as well, or record the exception.
- **Environments.** May production trust an image or pack signed for development? If the shared keys serve all
  environments, `environment` needs a value for that, because the tag cannot be changed later. Otherwise there is one
  shared set per environment.
- **Signing after a region loss.** Keys stay in their region. The DR region therefore has its own keys, whose public
  keys must be published in advance. If the shared home region is lost, no new image or pack can be signed, so not even
  a fix can be deployed. Decide whether to keep a standby key in another region.
- **Who may act as `psc-key-admin`.** The role can change a key's policy, so it could let itself sign, and would then
  get around the two approvals for packs. Its trust policy needs MFA, short sessions and a second approver.

**Before an apply, the roles must exist**: KMS rejects a policy that names a missing principal. That covers every role in
the manifest, including the testing account's worker manager, which §6 creates later than the keys.

**To confirm in the dev account**
- AWS accepts the rendered policies, and `psc-key-admin` can create, read back, tag and alias the keys.
- Each alias points to the right key: the mocked tests check only the key address the alias is given.
- A key listed as disabled can be planned and applied without errors.
- The tenant-key guard SCP does not block tagging a new service or signing key with `psc:key-class`.

### The evidence storage module

Who may do what is in `policies/s3/README.md`. The buckets themselves:

| | Quarantine | Intermediate | Evidence |
|---|---|---|---|
| Versioning | Off | Off | On; deleted versions go after 30 days |
| Expiry | 1 day, as a safety net | 1 day, as a safety net | None: retention is a business process |
| Default key | Quarantine key | Quarantine key | None on purpose: a write that names no tenant key is refused |
| Browser access (CORS) | POST from the portal's exact origins | None | None |

All three block public access and ACLs, keep S3 Bucket Keys off (they would replace the encryption context), and
are guarded against destruction.

- **Exports and reports need another bucket.** The API gives browsers download links for them (`getExport`, `getReport`).
  The evidence bucket refuses requests from outside the cell, and no API returns evidence objects themselves.
- **The 24-hour limit is not met by S3 alone.** A one-day rule can take about 48 hours or more. The pipeline deletes
  files when processing ends. For stuck uploads there is a sweep in the evidence service, which still
  needs its S3 adapter and a scheduled job (ADR-0010 amendment 10).
- **No copy in the DR region yet** (ADR-0024 rev 4). A decision is needed before the gate 22 drill.
- **The names contain a random suffix.** Choose it once per cell and region; changing it would replace the buckets,
  which the guard refuses.

**Before an apply:** the roles in `policies/s3/manifest.json` must exist, because S3 rejects a policy that grants to a
missing principal. The quarantine key and the S3 endpoint must exist too. A role that is deleted and created again
needs the policy applied again.

**To confirm in the dev account:** the list in `policies/s3/README.md`, real expiry times, and an upload from the
portal's origin and from a foreign one.

### The queue module

Who may send and receive is in `policies/sqs/README.md`. The queues themselves:

| | Scan | Parse | DLP | Dead-letter queues |
|---|---|---|---|---|
| Messages kept | 4 days | 4 days | 4 days | 14 days; for messages moved by SQS, counted from the first sending |
| Hidden after a receive | 5 min | 15 min | 5 min | Nobody receives |
| Deliveries before the dead-letter queue | 3 | 3 | 3 | – |

- **Standard queues, not FIFO** (ADR-0010 amendment 8).
- **Encryption with SQS's own keys.** Messages hold no file content: ids, object keys and hashes, and in the scan
  queue also the uploader's IP address, which S3 puts in its events. A key of our own would need S3 added to its key policy.
- **The module owns the quarantine bucket's notifications.** A bucket has one notification configuration. Configuring
  another one elsewhere would replace this one, and uploads would stop being scanned (alarm C-05).
- **Files uploaded before the notification exists are never announced.** Apply this module before the first upload.

**Before an apply:** the quarantine bucket, the SQS endpoint and the roles in `policies/sqs/manifest.json` must exist.

**To confirm in the dev account:** the list in `policies/sqs/README.md`.

### The parser module

Why it looks like this is in ADR-0010 amendment 13. Who may do what is in `policies/iam/README.md` and
`policies/endpoints/README.md`.

- **A VPC with three subnets and nothing else in it.** No internet gateway, no peering. A gateway endpoint for S3, two interface
  endpoints for ECR, and a DNS Firewall that lets five names through.
- **`iac_lint.py` lists every resource of this module.** A new one of any type fails until it is added there.
- **The container definition is compared as a whole** (`parser_render_check.py`), so a log, a shell or another user fails.
- **Old revisions of the task definition stay,** so that a worker can go back to one. A worker uses a new revision only when
  its setting `PSC_PARSER_TASK_DEFINITION` names it.

**Order in a root.** Take the bucket names from `modules/s3-evidence`, and give that module this one's endpoint id as
`parser_s3_endpoint_id`. The quarantine and intermediate buckets accept it, the evidence bucket does not. Apply the module after `eks`, because the launcher's trust policy names the
cluster. The launcher's pods need a Pod Identity association with its session tags on, which is AWS's default.

**Before an apply:**
- the image is in the `psc-parser` repository of the region, its signature is checked, and the repository's policy lets the execution role pull (the
  registry is in another account);
- the account has the ECS service-linked role;
- no EventBridge rule forwards ECS task events.

**To confirm in the dev account**
- **First, and before any real file:** who signs the downloads of image layers, so that `ReadImageLayers` can be limited to that identity (ADR-0010
  amendment 13, the open way out). Then try to get data out with keys of a foreign account.
- A task starts and pulls its image with these endpoints, without a log configuration, and `/work` is writable for user 10001, together with the
  read-only file system.
- Alpine's name lookup works behind the DNS Firewall. It asks for IPv4 and IPv6 at once and is stricter than Debian's about odd answers.
- The execution role's condition on the VPC holds for Fargate's own pull, and a task in another network gets no image.
- The links work through the gateway endpoint; a link of another role, another bucket and an unsigned request are refused.
- From inside a task nothing else answers: other DNS names, public addresses, the core VPC, another task.
- A second plan shows no change (ECS may drop the empty `command`), and the association can still be changed with its mutation protection on.
- Whether the execution role's trust policy may name our account as the source, as AWS shows for task roles.
- A failing DNS Firewall resolves nothing. Allowed names resolve although S3's names point on to others.
- ECS accepts each of the launcher's calls, among them `ListTasks` limited to the cluster and tags copied from the task definition, and
  refuses another cluster, task definition or role.
- What the task metadata service tells the program, and what CloudTrail and ECS events show of the links.

### The registry module

Why it looks like this is in ADR-0015 amendment 3. Who may do what is in `policies/ecr/README.md`.

- **Applied once per region,** in the CI account, always with the same `home_region`, `copy_regions` and `core_account_ids`. The region decides whether
  it becomes the home, which takes pushes, or a copy.
- **Copy regions first, then the home region.** Otherwise replication creates the missing repository itself, without our policy and with tags that can move.
- **A closed module:** `iac_lint.py` lists every resource, so a public repository or a pull-through cache fails, and in any other module
  or root every ECR resource does.
- **It owns the account's replication and scan settings** in each region. A second place that sets them would replace these.
- **Images pushed before a copy region is added are not copied.** Use AWS's backfill, or push the image again under a new tag.
- **Changing a repository's name or encryption replaces it,** which the guard refuses.

**Order with the parser.** The registry comes first. It needs the core accounts' numbers, and `psc-iac-deployer` of the CI account must exist and
apply it: AWS refuses a policy that locks out whoever sets it. If that role is lost, create it again under the same name, from the management account. Then an image must be pushed, signed and verified; then
`modules/parser` takes `repository_urls["psc-parser"]` with the digest.

**Withdrawing a bad image.** AWS does not copy deletions. Delete the digest in the home region and in every copy, and stop what runs it.

**Two roots can contradict each other.** Nothing compares the inputs of the roots yet: a second root could claim to be the home, and a home root with an empty
`copy_regions` removes the replication. Once the regions are decided, record them in one reviewed file under `policies/`, and check the inputs against it.

**Before the first push:** the SCPs of the CI account must be attached and tried (next section).

**To decide before the first apply:** the home region (the keys' home region, D-23, is the natural choice), the value of `environment` for a registry that
serves all environments, and who may act as `psc-ci-image-pusher` and `psc-ci-image-signer`.

**To confirm in the dev account**
- AWS accepts both policies, and the role in the core account can pull, through its endpoints, while another role there cannot.
- **The denials do not stop AWS's replication** out of the home region or into a copy, and an image arrives in a copy with the same digest.
- **Signatures are copied too.** AWS's pages do not say. If they are not, a copy's image could not be verified there, and the policy would have to let the signer push.
- Another role in the CI account cannot push, delete or change settings; nobody can push to a copy.
- AWS's basic scanner knows Alpine 3.25, and what it costs, if anything.

### The org-guardrails module

Attaches the organisation rules (ADR-0014 amendments 1 and 2, ADR-0015 amendment 4). Who may still do what is in `policies/scp/README.md`.

- **Applied in the management account.** It refuses other credentials, and a CI, log-archive, security or core account that is the management account or is given twice.
  It also refuses to run unless the accounts it is given are exactly those in the unit.
- **`platform_unit_id`** is the unit of every platform account, also the testing and pack-signing accounts (`other_accounts`). A new account in the unit must be named here before the next apply; a closed one until AWS
  no longer lists it. A platform account outside the unit and not named here goes unnoticed.
- **`security_account_id`** is the account of `guardduty` and `security-hub`, and only there can findings of Security Hub be changed. The same as in the roots of the detection modules; nothing compares them yet.
- **`core_accounts`** gives each core account its DR region. It may be empty at first. **A core account named under `other_accounts` by mistake gets neither its rule nor the tenant-key guard.** Changing a DR region
  changes where customers' keys may be copied.
- **`registry_regions`** is the home region and all copies, the same as in the registry's roots. Nothing compares them yet.
  A cluster in the CI account must run in one of them, because elsewhere its nodes cannot pull AWS's own images.
- **Before it:** the organisation has all features and the SCP policy type enabled, and AWS's `FullAWSAccess` stays attached everywhere. Without that one, everything is denied.
- **Check before attaching** that no public repository and no changed account-wide ECR setting exists in the CI account, and no snapshot is shared: afterwards an existing public repository cannot be removed, nor a share withdrawn.
- **The roles' trust policies** must meet the conditions in ADR-0014 amendment 1 and ADR-0015 amendment 4. Nobody signed in to an account can take its protected roles, so a named role in another
  account, itself protected there, or a suitable sign-in provider, must exist before the first apply there.
- **`OrganizationAccountAccessRole` must exist in every account of the unit** and trust only the management account. AWS creates it only in accounts created inside the organisation.
- **Set Bedrock's data retention to `none`** in every account and region used, before the first real request (ADR-0013 amendment 1). The rule only prevents other values.
- **Tearing down** a development environment needs a step from the management account for its log groups, detection and protected roles.

**Order:** create the unit and its accounts; attach the rules; create the protected roles from the management account. For the CI account: create the CI roles from the management account; apply the registry; try the calls below; push the first image.

**To drop a copy region:** take it out of the home root's `copy_regions` and apply; delete its repositories; check that none came back; only then shorten
`registry_regions`. Replication is not held by the SCP, so in another order it could create a repository without our policy that nobody can delete.
**To add one,** extend `registry_regions` first.

**If the log archive locks out `psc-iac-deployer`** by a wrong bucket policy, nobody in that account can repair it, not even the root user. The management account must take `log-archive` off
for the repair, which is an emergency change with alarm C-02.

**To take a rule away** needs a reviewed change, because both resources refuse destruction.

**Before attaching the rules,** read in every account and region whether Security Hub or GuardDuty has an administrator accepted by invitation (`GetAdministratorAccount`). The rules stop new ones but do not remove an old one.
Read also Security Hub's automation rules, and findings with a status other than `NEW`: what was hidden before stays hidden, and C-10b stays quiet about it.

**To confirm in test accounts under the same rules,** never first in the real ones. In every account
- An administrator and the root user cannot delete a log group, stop a trail, switch off GuardDuty, change or take a protected role, change a sign-in provider, close the account, or switch on Bedrock's request logging.
- A role in another account that the trust policy names can take `psc-iac-deployer`; the same role in the same account cannot. This shows that AWS sends `aws:ResourceAccount` with the call.
- An IAM workload identity provider cannot give out a protected role.
- Bedrock's data retention can be set to `none` and to nothing else, on both endpoints. The models we use answer under `none`, and no response is stored.
- An administrator, the root user and `psc-iac-deployer` cannot change a finding in Security Hub or make an automation rule for it. In the security account an administrator can change a finding.
- An administrator cannot switch Security Hub on. AWS still switches it on by itself in a new account.
- Nobody can switch on Security Hub's network scan or accept an invitation from another account's Security Hub or GuardDuty.
- `psc-iac-deployer` can still create and change log groups and detection. The management account can still remove both.

In a core account
- Offboarding can delete a customer's key, and nobody else can. A key can be copied to the DR region and to no other.
- The backup job runs, and expired recovery points disappear. Which role deletes them?
- Nobody can share a snapshot, and AWS Backup's own copies to the DR region still work.
- An administrator cannot change a database's backup retention, nor its parameter groups.
- AWS Backup can switch on continuous backup of a database. If it does so with the plan's role, that role must be excepted and protected.

In the log-archive account
- Nobody can delete an object or change its encryption key; an expiry rule still deletes it.
- An administrator can neither change nor take `psc-audit-verifier`.

In the CI account
- AWS accepts the policy, and the registry module still applies in the home region and a copy.
- An administrator and the root user cannot push, create a repository, set replication, change, pass or take one of the five roles, or add a sign-in provider.
- Nobody can use ECR in another region, create a public repository or a pull-through cache, or leave the organisation.
- The pusher can push, the signer can sign, and replication still fills the copies.
- The management account can still take `OrganizationAccountAccessRole` and change the five roles.
- Each of the four `psc-` roles can be taken in its permitted way, and not from inside the account.
- If a cluster runs there: a node starts.
- What CloudTrail shows of a denied call.

### The log-archive modules

Why they look like this is in ADR-0017 amendment 4. Who may do what is in `policies/log-archive/README.md`.

| | `audit-anchors` | `trail-archive` |
|---|---|---|
| One per | Cell and environment | Organisation |
| Lock in production | 7 years, compliance mode | 366 days, compliance mode |
| Lock elsewhere | 30 days, governance mode | 1 day, governance mode, only for a separate test organisation |
| Expiry | None in production; otherwise 365 days | 400 days; 7 in a test organisation |

- **A production apply cannot be taken back.** What is written once stays for the whole period, and the bucket with it. Try everything with `environment = "dev"` first.
- **Lock and expiry are written out in the modules** and are not inputs. `iac_lint.py` refuses a variable there, an expiry by tag, and any resource it does not list.
- **`current_epoch`** starts at `"0"`. After a restore: `"none"`, then the next number (DR runbook, step 4a). Going back to an old number would let the old timeline write again; nothing but review prevents it.
- **`cell_regions`** names the primary and DR region, which the bucket must avoid. For the trail, those of all cells. Nothing compares them with the cells' roots yet.
- **No replication.** The loss of the third region would take the anchors with it. The database's own records and their chain remain.
- **The trail must not name a KMS key,** and must be the one whose name and home region the module gets. A trail with another name or in another region cannot write.

**Order.** Attach the organisation rules; create the three `psc-audit-` roles, because S3 refuses a policy that names a missing role; then the buckets; then the trail. A role that is deleted and created
again needs the policy applied again.

**Decide before the restore works outside local mode:** who reads the CloudTrail evidence (ADR-0017 amendment 4, open conflict).

**To confirm in a test organisation:** the list in `policies/log-archive/README.md`, before the first production apply.

### The trail module (`org-trail`)

Why it looks like this is in ADR-0013 amendment 2. What raises an alarm is in `policies/detection/README.md`.

- **One per organisation,** applied in the management account. No organisation rule protects it there.
- **Order.** Give CloudTrail trusted access in the organisation; create the bucket (`trail-archive`, same trail name and home region); apply this module; subscribe the on-call to the topic and confirm it with `AuthenticateOnUnsubscribe=true`, otherwise anybody with a message can end the subscription;
  raise one alarm on purpose. Until somebody is subscribed, every alarm goes nowhere.
- **`bucket_name`** is the output of `trail-archive`. **`anchor_buckets` and `evidence_buckets`** must grow with every new cell, otherwise C-04, C-12 and D-09 do not see its objects. The output `watched_buckets` shows them; nothing compares them with the cells' roots yet.
- **Applying it raises C-01, C-03 and C-06** through its own changes.
- **To confirm in a test organisation:** the list in `policies/detection/README.md`.

### The GuardDuty modules (`org-detection`, `guardduty`)

Why they look like this is in ADR-0013 amendment 3. What is on is in `policies/detection/guardduty.json`.

- **Two roots.** `org-detection` in the management account, then `guardduty` in the security account with the home region as the provider's region. Both get the same `optin_regions`; their outputs `regions` must be equal.
- **Before the first apply.** Create the security account, put it into the platform unit and name it as `security_account_id` of `org-guardrails`. In the organisation, give GuardDuty trusted access and enable the policy type for AI services.
- **Look for earlier detectors first,** in every account and region. What is off here is not switched off where GuardDuty already runs. After the apply, read the protections of each such account, and of the
  management account, and switch off what should be off (`UpdateMemberDetectors`).
- **Apply `guardduty` right after `org-detection`.** Naming the administrator may switch GuardDuty on in the security account, with AWS's defaults. Then import those detectors in the root, one per region, before the apply.
- **After it.** Subscribe the on-call to `psc-alarms-p1-findings` with `AuthenticateOnUnsubscribe=true`; this is a second topic beside the one of `org-trail`. Send a sample finding from two regions. **Only when both have arrived does C-10 count as working.** Repeat this every quarter.
- **`security_account_id`** is also an input of `org-trail`, whose C-01b watches the rules and the topic there. Applying `guardduty` raises C-01, C-01b, C-06 and C-14, applying `org-detection` C-01b and C-02.
- **A new opt-in region** goes into `optin_regions` of both roots before anybody works in it.
- **To confirm in a test organisation:** the list in `policies/detection/README.md`.

### The Security Hub modules (`org-detection`, `security-hub`)

Why they look like this is in ADR-0013 amendment 4. The checks are in `policies/detection/security-hub.json`.

- **Order:** `org-detection`, `guardduty`, `security-hub`. The last one looks up the topic of `guardduty` and stops without it.
- **Before the first apply.** Give Security Hub trusted access and enable the policy type `SECURITYHUB_POLICY` in the organisation. Create the service-linked roles of Security Hub in the management account if they are missing.
- **`security_hub_regions`** is the same list in both roots, and `home_region` the same as for `guardduty`; the outputs `security_hub_regions` must be equal. Nothing compares the roots yet.
  It names the primary, DR and third region of every cell. **A new cell in a new region is not checked** until its regions are added. An opt-in region must also stand in `optin_regions`.
- **`organization_root_id`** is an output of `org-detection`.
- **Look for earlier settings first.** An account that set up Security Hub or AWS Config itself may keep parts of it.
- **After it: does the recorder run?** In one account and region, look for the recorder `AWSConfigurationRecorderForSecurityHubCSPM` and for results of checks that need it, such as S3.2. A few checks run without it, and Config.1 always passes, so neither proves anything. **Without the recorder C-10b misses most failures.** Then stop and decide again (ADR-0013 amendment 4). Read the plan of every account too: it must be the one without charge.
- **The first run reports many failures.** Work through the critical ones before the on-call is subscribed. If they already are, because of C-10, announce it.
- **C-10b counts as working** only after a failed critical check in a test account, in two regions, has reached the on-call.
  Repeat this every quarter.
- **Is every account covered?** After the apply and every quarter, list the policy associations: every account and unit must inherit `psc-checks`, with status success. A setting made directly on an account or unit may win over the one on the root, and the plan does not show it.
- **Is Security Hub on in the security account?** Naming the administrator should switch it on. If it does not, `security-hub` fails at its first resource; if it brings AWS's default sets of checks, `psc-checks` replaces them.
- **Home region:** in the geography of the first cell, because findings hold tenant IDs (ADR-0013 amendment 4).
- **Applying `security-hub` raises C-01b and C-14,** applying `org-detection` C-01b and C-02. Security Hub's own work may keep C-01b on for a while; look at the log group meanwhile, because an alarm that is on reports nothing new.
- **To confirm in a test organisation:** the list in `policies/detection/README.md`.

### The database modules

`data` runs in the core account in the cell's region, `data-copy` in the same account in the second region with a state of its own there.

- **Who gets in.** Only workloads with the client security group. NetworkPolicy stays in force as well.
  - `business`: Core, the audit batcher, the migration and role jobs, and the restore tool.
  - `checkpoint`: the AI service and the job that sets up its database.
  - The audit verifier runs in the log-archive account. Its way to the data is still open: LLD names a read-only replica, which this module does not have. Any other rule on a database's group is removed by the next apply.
- **Clients check the certificate** with `sslmode=verify-full` and AWS's current list of certificate authorities. TLS alone would not notice a wrong database.
- **The master user is for emergencies.** AWS keeps its password in Secrets Manager and changes it by itself. Creating the roles is the first use.
- **Its password can be read** by anybody in the account with the permission for that secret; no rule or alarm of ours limits it yet. The security group still limits where it can be used.
- **After a restore, the database gets a new name** with the next number in `generations`, because the audit programs tell databases apart by their address. Raising the number alone does not work: the plan would replace the log groups and the replication, which `prevent_destroy` refuses.
  The steps, **not tried yet**, for the restored database. **Between the restore call and the epoch row nothing is applied to the restored database itself,** because the audit restore reports every such change (ADR-0017 amendment 2, point 6). So the restore call must name every setting of `modules/data`, also IAM database authentication and the managed master password.
  1. Create the log groups of the new name with 365 days, then restore under the new name.
  2. Give `audit-batcher` the new resource ID and the batcher the new address, both compared by a second person. Until then it cannot log in. An anchor cannot be taken back.
     Keep the batcher at zero replicas until the epoch row exists; only `anchor-pending` runs, as a step of the audit restore procedure (drill runbook, 4a). The steps below come after the epoch row.
  3. Take the old database and its log groups out of the state, without deleting them.
  4. Raise the number, then import the restored database and the new log groups.
  5. In `data-copy`, take the old replication out of the state and start the new one. Until it has caught up, the restored database has no copy in the second region.
  6. Apply only a plan that renames and replaces nothing. Never use `-target` here: it could rename the old database.
- **A new cell starts at 1.** The batcher takes every higher number for a restore and seals nothing until an epoch is declared. An empty database that replaces a deleted one therefore needs a new cell number.
- **A number is never used twice** for the same database, not even after a drill. Nothing enforces this yet: the review compares it with the earlier ones.
- **Changes of settings wait for a restart.** After a change in `policies/database/parameters.json`, restart in the maintenance window. A restart raises D-09.
- **A new PostgreSQL version** is a change of `engine_version`, tried by `make db-settings-check` first. Nothing updates by itself, so somebody must follow the security releases (NFR-SEC-05).
  A change waits for the weekly window. For an urgent one, apply the waiting maintenance by hand, which restarts the database.
- **Storage only grows,** up to `max_storage_gb`. When that is reached, the database stops writing. A-04 is to warn before.
- **Login with an AWS role** is on for `business` only, for the audit batcher. AWS asks for 300 to 1000 MiB of spare memory for it, so do not choose the smallest class there. The job that creates the roles must run `GRANT rds_iam TO psc_audit` and create the database under the name `psc`, the only one the audit programs accept.
- **Before the first real anchor:** restore a copy in the dev account, give it the old name, and see the batcher's login refused (ADR-0017 amendment 6).
- **Order:** `kms` in both regions, `network`, `data`, then `data-copy` with the outputs of `data`; `audit-batcher` after `data`, `eks` and `audit-anchors`.
- **Deleting a database** takes a step in the console first (deletion protection), raises D-10, and leaves the backups and a last snapshot.
  That snapshot never expires: `psc-backup-lifecycle` must delete it within 35 days (ADR-0024 decision 6(c)).
- **Check by hand** that the subnets given as `business` are the business ones: the module cannot tell a swap from the IDs.
- **Before a real database:** `make db-settings-check` shows only that PostgreSQL takes the settings. RDS may refuse one, at the apply. Security Hub will probably report that enhanced monitoring and another port are missing, and for `checkpoint` also login through AWS identities;
  the last waits for the decision how services log in, the others are accepted.
- **To confirm in the dev account:** the points of ADR-0024 rev 5; that the log groups made here are the ones RDS writes to; and that a pod without the client group cannot connect.

## 6. Order of work once the inputs arrive

1. Accounts, the management root and organisation guardrails, the state account (Q4, ADR-0014),
   `trail-archive`, `audit-anchors` and `detection`, so detection and alarms exist before any data does.
2. `network`, `egress` and `eks` for the dev cell; reachability gate (L2 assumptions).
3. `kms`, `data` (L3 decisions; L1 role defaults) and `registry`; `s3-evidence`, `parser` and `sqs` together (1.5c-2 AWS), because
   the buckets and the parsers' endpoint name each other.
4. `internal-ca`, `edge`, `portal`, `identity` and `observability` (alarms
   from `ALARMS.md`).
5. `testing-account`.
6. DR region and the gate 22 drill (`documentation/operations/DR_DRILL_RUNBOOK.md`).
