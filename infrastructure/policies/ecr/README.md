# Repository policies of the container registry

Who may use the image repositories in the CI account (ADR-0015 amendment 3, TM-25). `modules/registry` fills the placeholders.
`make infra-check` checks the templates; `make iac-check` checks what the module makes of them.

| Repository | May pull |
|---|---|
| `psc-parser` | `psc-parser-execution`, in every core account given to the module |

| | Home region (`repository.json`) | Copy (`replica.json`) |
|---|---|---|
| Push | `psc-ci-image-pusher` and `psc-ci-image-signer` | Nobody; AWS's replication writes the copies |
| Fill it by replication or a pull-through cache | Nobody | AWS's replication only |
| Change settings, delete images or the repository | `psc-iac-deployer` | `psc-iac-deployer` |

- **ECR cannot tell an image from a signature.** Both roles can push both. What counts is that only the signer can use the
  signing key, and that the signature is checked before an image runs.
- **Deny statements limit who writes,** because in the CI account an IAM policy can allow access without the repository policy.
- **Reading is not denied to others in the CI account.** Images hold no secrets.
- **The core account is the principal, with the role in a condition.** ECR may refuse a policy that names a role which does not
  exist, and the role's own module needs the image first. The role also needs its own IAM permission, which `policies/iam` limits
  to the parsers' network.
- **Not covered by these policies:** the registry's replication and scan settings. They belong to the account. Somebody with administrator rights in
  the CI account could use them to copy an image into the copy regions from elsewhere, or change who may take the roles above. The SCP in
  `policies/scp` denies both, but not control over what those roles' trust policies name, and must be attached before the first push (ADR-0015 amendment 4); alarms C-06 and C-15 are specified to report it, once the organisation's
  trail exists.

## Rules the linter enforces (`ci-cd/scripts/ecr_policy_lint.py`)

- Each policy has exactly the statements the linter builds. A missing, changed or extra one fails.
- Repositories and pulling roles are fixed in the linter's code. `manifest.json` repeats them and must agree.

A new repository needs an entry in both, and its role an IAM policy. Its image needs its own build, check and scan first.
