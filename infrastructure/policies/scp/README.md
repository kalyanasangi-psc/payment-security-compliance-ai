# Organisation rules

Service control policies (SCPs) for the platform's accounts (ADR-0014 amendments 1 to 3; ADR-0015 amendment 4 for the CI account). `modules/org-guardrails` fills the
placeholders and attaches them. `make infra-check` checks the templates; `make iac-check` checks what the module makes of them.

| File | Attached to |
|---|---|
| `platform.json` | The organisational unit that holds every platform account |
| `core-account.json` | Each core account |
| `../kms/scp-tenant-key-guard.json` | Each core account, with its own DR region. Described in `policies/kms/README.md` |
| `log-archive.json` | The log-archive account |
| `ci-account.json` | The CI account |

"The management account" below means its role `OrganizationAccountAccessRole` in the account.

| In every platform account | Who may |
|---|---|
| Delete log groups and log streams | The management account |
| Change how long logs are kept, or what masks, forwards, exports, transforms or encrypts them | `psc-iac-deployer`, the management account |
| Remove or stop CloudTrail, Config, GuardDuty, Security Hub, Access Analyzer, network flow logs or DNS query logs | The management account |
| Change their settings, switch Security Hub on by hand, or hide findings of GuardDuty or Access Analyzer by a filter or rule | `psc-iac-deployer`, the management account. **Settings can also make detection useless,** for example record nothing. Archiving named findings of GuardDuty and Access Analyzer stays open to all |
| Accept an invitation by which another account would manage Security Hub or GuardDuty | Nobody |
| Change a finding in Security Hub, for example mark it as handled. By a filter or an automation rule: only `psc-iac-deployer` and `OrganizationAccountAccessRole` of that account | Everybody whose permissions allow it, but only in the security account (ADR-0014 amendment 2) |
| Switch on Bedrock's request logging, or set up storage for retained requests | Nobody |
| Start GuardDuty's AI analyst, which may process findings in other regions; start a malware scan of a disk or file, or set one up for stored files; switch on Security Hub's network scan | Nobody |
| Export GuardDuty's findings to a bucket | `psc-iac-deployer`, the management account |
| Set Bedrock's data retention, or create or change a Bedrock project | Everybody whose permissions allow it, but only with the mode `none` |
| Create, change, delete or pass on `psc-iac-deployer`, `psc-key-admin`, `psc-pack-signing-service`, `OrganizationAccountAccessRole` | The management account |
| Take one of these four from inside the account | Nobody. Callers from another account need the role's trust policy |
| Change sign-in providers (OIDC, SAML) | The management account |
| Switch a region on or off | The management account |
| Leave the organisation, or close the account | Nobody |

| In a core account, besides | Who may |
|---|---|
| Create, change, delete or pass on `psc-tenant-offboarding`, `psc-tenant-key-provisioner`, `psc-backup-lifecycle` | The management account |
| The same for `psc-core`, `psc-dlp-stage`, `psc-audit-batcher`, `psc-audit-restore`, `psc-database-setup` | `psc-iac-deployer`, the management account |
| Take one of these eight from inside the account | Nobody. Callers from another account need the role's trust policy |
| Delete database snapshots, automated backups, recovery points or vaults, or shorten their life | `psc-backup-lifecycle` |
| Share a snapshot or vault with another account, export a snapshot, or copy a database to a data warehouse by an integration | Nobody. Copies by AWS Backup need cross-account backup, which only the management account can switch on |
| Log in to a database through AWS instead of with a password (`rds-db:connect`) | `psc-audit-batcher` (ADR-0014 amendment 3) |
| Read a secret that AWS keeps for a database, or open it to another account or region | `psc-database-setup` (ADR-0014 amendment 4) |
| Change backup plans, a vault's lock or who may use it; stop a backup job; change or delete a database or its parameter groups, or detach its DR copy | `psc-iac-deployer`, the management account |

| In the log-archive account, besides | Who may |
|---|---|
| Delete objects, versions, their tags, or buckets; bypass a lock; change an object's encryption key | Nobody. Expiry rules keep working |
| Change bucket policy, expiry, versioning, replication, encryption, public access, or a lock; set up inventories, metadata tables, events, analytics, metrics, Storage Lens, website, CORS, requester-pays, tiering or a default storage class | `psc-iac-deployer` |
| Disable or delete a key, or change its policy | The management account |
| Create, change, delete or pass on `psc-audit-verifier` | `psc-iac-deployer`, the management account |
| Take it from inside the account | Nobody. Callers from another account need the role's trust policy. Whoever controls the program that runs as it needs no taking (ADR-0014 amendment 1) |

Overwriting by writers from other accounts is refused by the bucket policies in `policies/log-archive`, which this rule does not replace.

| In the CI account | Who may |
|---|---|
| Push images and signatures | `psc-ci-image-pusher`, `psc-ci-image-signer` |
| Create, change and delete repositories; replication and scan settings | `psc-iac-deployer` |
| Registry policy, pull-through caches, creation templates, ECR's own signing setup, account-wide ECR settings, public repositories | Nobody. `psc-iac-deployer` can remove an existing registry policy, cache, template or signing setup |
| Any use of ECR outside the registry's regions, also pulling AWS's own images | Nobody |
| Create, change, delete or pass on the three roles above, `psc-key-admin` and `OrganizationAccountAccessRole` | The management account, through `OrganizationAccountAccessRole` |
| Take one of these five roles from inside the account | Nobody, not even another of the five |
| Change sign-in providers (OIDC, SAML) | The management account, through `OrganizationAccountAccessRole` |
| Leave the organisation | Nobody |

- **An SCP only denies.** The roles still need their own permissions.
- **It does not apply to** the management account, AWS's service-linked roles (replication is one) and principals of other accounts. The repository policies
  in `policies/ecr` stay necessary.
- **Who may take the guarded roles is only half covered.** The SCP stops callers inside the account. It does not see a service such as EKS Pod Identity, another
  account, or a sign-in provider's token. The roles' trust policies must carry that part, see ADR-0014 amendment 1 and ADR-0015 amendment 4.
- **Give the guarded roles inline policies only.** The SCP does not protect a managed policy that is attached to them.
- **A service cannot be given a guarded role,** not even by `psc-iac-deployer`, except `psc-core`, `psc-dlp-stage` and the three `psc-audit-` roles. If Jenkins needs that, the CI rule has to change.
- **Stars stand only at the end of an action.** AWS has not always accepted them elsewhere in an SCP.

## Rules the linter enforces (`ci-cd/scripts/scp_policy_lint.py`)

- Each policy has exactly the statements the linter builds, and fits AWS's limit of 10,240 characters.
- The CI account's role names come from the linter of the repository policies.
- AWS allows ten SCPs per account or unit. The module attaches at most two, beside `FullAWSAccess`.
- Its tests ask who may use each changing action that AWS lists for the services concerned (`tests/data/aws_actions.json`, read on 2026-12-26), the tenant-key guard's included. The
  evaluator is ours, not AWS's. Every action must be denied somewhere or stand in that file's
  `open` list, so none is left undecided. That list was judged by the actions' names. It does not update itself: an action that AWS adds later is noticed only when the file is read again.
