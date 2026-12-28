# ADR-0014 — IaC tool: OpenTofu

| Status | **Approved** 2026-12-22 by the product owner (D-22): OpenTofu; amendment 1 (organisation rules) approved 2026-12-26; amendment 2 (Security Hub's findings) approved 2026-12-27; amendment 3 (login to databases) approved 2026-12-28 |
|---|---|
| Sources | P03-S11 (Terraform), CLAUDE.md §3, LICENSING_REGISTER §2 |

**Context.** Terraform ≥ 1.6 is under BUSL-1.1 (verify). Internal use to deploy our own SaaS is generally permitted; the restriction concerns offering competing services. Customer onboarding templates (FR-COL-03) are distributed to customers.

**Options.** (a) Terraform (mandated; legal confirms BUSL use is acceptable) — **default**. (b) OpenTofu (MPL-2.0, drop-in for most HCL).
**Proposal.** Write HCL compatible with both; decide after legal review. Customer onboarding role templates also provided as CloudFormation (no licence question).
**Security / Compliance.** Same; state in encrypted S3 with locking; plans reviewed in CI.
**Cost.** None for either OSS CLI.
**Requirement impact.** P03-S11; switching to OpenTofu would be a deviation needing approval.

## Decision (2026-12-22, D-22)

**OpenTofu** (option b). This is an approved deviation from P03-S11 and the CLAUDE.md §3 baseline. The text above is kept as the record of the options.

- **Why.** Our licence policy forbids BUSL-1.1 (LICENSING_REGISTER), so Terraform would need an exception. OpenTofu is MPL-2.0, which the policy allows with notice; the general legal confirmation for that category is still open.
- **Compatibility.** Code uses only features both tools support, so a return to Terraform stays possible. OpenTofu-only features, such as built-in state encryption, need their own review, because using one ends that compatibility.
- **CLI.** It may be used locally and in CI for `fmt`, `validate`, `init` without a backend, and `test` with a mocked provider (the last two approved with the I1 plan, 2026-12-22). None of these uses AWS credentials. `plan` and `apply` against an account wait for the account approval.
- **Enforcement.** `ci-cd/scripts/iac_lint.py` rejects the OpenTofu-only features it knows, and `make iac-check` runs with an empty environment.
- **Unchanged.** State in encrypted S3 with locking, plans reviewed in CI, and customer onboarding templates as CloudFormation. The Terraform onboarding templates the HLD plans for customers (D18) are written in HCL that works with both.

## Amendment 1 — The platform's organisation rules (approved 2026-12-26)

| Status | **Approved** 2026-12-26 by the product owner, with the plan. This approves only the amendment, not attaching the rules on AWS |
|---|---|
| Adds | Three service control policies (SCPs) beside the CI account's (ADR-0015 amendment 4), and the attachment of the tenant-key guard (ADR-0030) |

An SCP also binds an account's administrators and its root user. The policies are in `infrastructure/policies/scp` and `policies/kms`; `modules/org-guardrails` attaches
them from the management account. Who may still do what is listed in `infrastructure/policies/scp/README.md`.

1. **One organisational unit holds every platform account,** and one rule (`platform.json`) is attached to it. A new account in the unit is covered at once. The module names
   every account of the unit and refuses to run if the two lists differ, so a core account cannot be left without its own rules unnoticed.
   - Log groups and log streams are deleted, and detection is removed or stopped, only from the management account. Detection means CloudTrail, Config, GuardDuty, Security Hub,
     Access Analyzer, network flow logs and DNS query logs.
   - `psc-iac-deployer` may also change log and detection settings. Nobody else can. **Through settings it can still make detection useless,** for example record nothing.
   - `psc-iac-deployer`, `psc-key-admin`, `psc-pack-signing-service` and `OrganizationAccountAccessRole` change only from the management account.
   - Sign-in providers (OIDC, SAML) change only from the management account, because a protected role may trust one.
   - Bedrock's request logging stays off, and its data retention can only be `none` (ADR-0013 amendment 1).
   - Nobody can start GuardDuty's AI analyst or a malware scan; only `psc-iac-deployer` and the management account can export its findings (added 2026-12-27, ADR-0013 amendment 3).
   - No account can leave the organisation or be closed from inside. Regions are switched on and off only from the management account: with a region go its keys, backups and detection.
2. **Each core account** also gets `core-account.json` and the tenant-key guard with its own DR region. The roles that guard and the backup rule except cannot be changed by the
   account's administrators, otherwise the exceptions would be worth nothing.
3. **The log-archive account** also gets `log-archive.json`. Nobody deletes objects or buckets there. Expiry rules keep working, because they are not a caller.
   Since ADR-0017 amendment 4 (2026-12-26) the rules also protect `psc-audit-batcher` and `psc-audit-restore` in core accounts and `psc-audit-verifier` here, like `psc-core`.
4. **Nobody inside an account can take one of its protected roles,** not even another protected role. This is the lesson of ADR-0015 amendment 4. Callers from other accounts are left to the
   role's trust policy, see the first condition below.
5. **Databases** in a core account, and their parameter groups with the audit settings, are changed or deleted only by `psc-iac-deployer` or the management account. Setting a database's backup retention to 0 deletes its automated backups,
   and switching off its deletion protection opens the way to deleting it. **Price:** an urgent change, such as a bigger instance, goes through the deployer too.

**Price.** Tearing down a development environment, its log groups included, needs a step from the management account.

**Conditions before attaching**
- The conditions of ADR-0015 amendment 4 on trust policies hold for every protected role in every account: no trust in the account as a whole, in a role that is not protected in its own
  account, or in a
  cluster, sign-in provider or workload identity provider that the account's administrators control. Nor in a compute service (Lambda, ECS, EC2) whose code they can change or enter:
  they would act as the role without taking it. This matters most for offboarding, backups and pack signing.
- **The role by which Jenkins deploys has no name yet and is not protected.** Whoever takes it would be `psc-iac-deployer` in every account that trusts it. Before any role trusts it, it must
  join the protected roles in these rules, in the account where it lives. This is decided with Jenkins. An SCP does not see a role being taken by a service, another account or a sign-in provider's token.
  For `psc-core` and `psc-dlp-stage`, which run in the core cluster, that means: whoever administers the cluster can still get them.
- `OrganizationAccountAccessRole` exists in every account of the unit and trusts only the management account. With AWS Control Tower the name differs, and the rules must change.
- Protected roles get inline policies only. The rules do not protect a managed policy attached to them.

**What the rules do not stop**
- The management account, AWS's service-linked roles, principals of other accounts, and whoever controls `psc-iac-deployer`.
- Alarms and event rules being changed (CloudWatch, EventBridge), and logs of services not named above.
- The roles by which logs are delivered, for example those of flow logs and Config. Breaking one stops the logs. The later `detection` module must use service-linked roles or
  delivery to S3, or these roles must be protected too.
- AWS's newer IAM workload identity providers: whether they can give out a protected role is not known. To be tried.
- Failover of a global database, which can lose data, stays open to administrators. We do not use one (ADR-0024 rev 5). The failover of an RDS instance to its standby loses no committed data; it raises D-09.
- They set nothing. Detection and Bedrock's retention must be set up in every account and region.
- Whether the denial of closing an account also stops its root user is to be tried.
- The evaluator behind the tests is ours, not AWS's. Every rule is tried in a test account first.

## Amendment 2 — Who may change Security Hub's findings and switch it on (approved 2026-12-27)

| Status | **Approved** 2026-12-27 by the product owner, with the plan. This approves only the amendment, not attaching the rules on AWS |
|---|---|
| Changes | `platform.json`, the rule for every platform account (amendment 1), and alarm C-01b |

AWS lets every account change the status and severity of its own findings. So whoever made a wrong setting could also silence alarm C-10b about it (ADR-0013 amendment 4).

1. **Findings are changed only from the security account.** In every other platform account nobody can, not even `psc-iac-deployer` or `OrganizationAccountAccessRole`. The calls `BatchUpdateFindings` and `BatchUpdateFindingsV2` use one
   permission. The older `UpdateFindings` works by a filter, and automation rules change findings by themselves. They can hide everything at once, so in the security account they stay with the deployer and the management account.
   The rule covers changes made through Security Hub. Findings of GuardDuty and Access Analyzer can still be archived in those services.
2. **Security Hub is switched on only by `psc-iac-deployer` and the management account.** The newer call takes the paid plan when it names none.
3. **Nobody switches on its network scan** (`EnableSecurityHubFeatureV2`). It belongs to the paid plan and would scan our networks without the authorisation that our own tests need.
4. **C-01b reports a finding changed outside the security account.** The organisation rules do not bind the management account or an account outside the platform's unit, so there the alarm is the only guard.
5. **Nobody accepts an invitation by which an outside account would manage our Security Hub or GuardDuty** (decided 2026-12-27, after the security review). Such an administrator could read and change an account's findings, and no rule of ours binds it. We only use membership through the organisation. An attempt raises C-01b.

**Price.** A team that owns an account cannot mark its findings as handled. The security team does it.

**What this does not stop**
- In the security account everybody with the permission can still silence a finding, and no alarm reports it. Limiting it to named roles waits for the decision who works there.
- Whoever may take a role in the security account counts as inside it, wherever they come from. The roles' trust policies decide that.
- Whoever controls `psc-iac-deployer` can still switch checks off. C-01b reports it.
- **An account can keep a check from seeing a resource,** for example with a bucket policy that denies AWS Config. No finding is changed, but the check may give no result or keep its last one. For buckets C-05 reports the change of the policy; other resources may have no alarm.
- An outside administrator that an account accepted before these rules were attached stays. That is checked by hand before (`infrastructure/README.md`).
- Open and undecided: Security Hub's own export (`StartExportJobV2`), connectors and tickets, which can send findings elsewhere. GuardDuty's export is already limited.
- The security account's number is an input of `org-guardrails`. With a wrong one, nobody in the right account could work on findings, and the other account could. The module refuses a number that is not in the unit or has another task.

**To confirm in a test organisation:** AWS switches accounts on through its own service role, which these rules do not touch; a refused change raises S-03; in which account CloudTrail records a change that the security account makes to a finding of another one.

## Amendment 3 — Who may log in to a database through AWS (approved 2026-12-28)

Approved by the product owner with the plan of ADR-0017 amendment 6 (D-29). It changes `core-account.json`.

In a core account only `psc-audit-batcher` may use `rds-db:connect`. AWS asks no password for this login, so an administrator with the permission could otherwise be any database user that is set up for it.
When it is decided how Core and the AI service log in, their roles may have to be added.

**What this does not stop:** logging in with a password, for example the one of `psc_master`, and changing the batcher's role through `psc-iac-deployer`.

**To confirm in a test organisation:** that AWS applies organisation rules to this permission. Its documentation does not say so.

## Amendment 4 — Who may read the emergency password of a database (approved 2026-12-28)

Approved by the product owner with the plan of ADR-0024 rev 6 (D-30). It changes `core-account.json`.

1. **In a core account only `psc-database-setup` may read a secret that AWS keeps for a database** (its name starts with `rds!`), or open it to another account: by a policy on the secret or by a copy elsewhere. Reading many at once needs the same right for each secret.
2. **`psc-database-setup` is protected like the batcher's role:** only `psc-iac-deployer` and the management account change it, and nobody inside the account takes it. EKS gives it to the job's pods.
3. **Alarm C-16** reports every reading, successful or refused, in every account, and every attempt to open any secret to another account.

**What this does not stop**
- In an emergency nobody can read the password by hand. Either the job runs, or the management account, which this rule does bind inside a core account, first detaches the rule. That raises C-02.
- **Setting a new password.** Whoever may change the database (`psc-iac-deployer`, the management account) can give `psc_master` a password they know. D-10 reports the change.
- Whoever may start a pod with the job's service account gets its role. The admission rule that binds names to signed images is still open (`infrastructure/k8s/README.md`).
- Whoever controls `psc-iac-deployer` can change the role. C-06 reports it.

**To confirm in a test organisation:** what CloudTrail records as the secret's name, also when many are read with one call; that AWS itself can still change the password, which it does through its own service.
