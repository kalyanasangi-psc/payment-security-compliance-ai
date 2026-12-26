# Organisation rule of the CI account

A service control policy (SCP) for the account that holds the image registry (ADR-0015 amendment 4, TM-25). `modules/org-guardrails` fills the
placeholders and attaches it. `make infra-check` checks the template; `make iac-check` checks what the module makes of it. The tenant-key guard is
another SCP and stays in `policies/kms`.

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
  account, or a sign-in provider's token. The roles' trust policies must carry that part, see ADR-0015 amendment 4.
- **Give the guarded roles inline policies only.** The SCP does not protect a managed policy that is attached to them.
- **A service cannot be given a guarded role,** not even by `psc-iac-deployer`. If Jenkins needs that, this policy has to change.
- **Stars stand only at the end of an action.** AWS has not always accepted them elsewhere in an SCP.

## Rules the linter enforces (`ci-cd/scripts/scp_policy_lint.py`)

- The policy has exactly the statements the linter builds, and fits AWS's limit of 10,240 characters.
- Role names come from the linter of the repository policies.
- Its tests ask for every ECR action that AWS listed on 2026-12-26 who may use it, in a used and an unused region. The evaluator is ours, not AWS's.
