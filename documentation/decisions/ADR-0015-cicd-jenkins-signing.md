# ADR-0015 — Jenkins with ephemeral agents; separate image and pack signing

| Status | Proposed · rev 2 · 2026-11-30 (AR-31 applied) |
|---|---|
| Sources | P03-S11, P13-S65, P13-S66, P02-S07, R-14 |

**Decision.**
1. Jenkins controller (hardened, pinned minimal plugins, SSO) with ephemeral Kubernetes agents in a separate CI account. Stages: build → unit/integration/contract → SAST (Semgrep with self-authored or permissive rules) → SCA (Trivy/OSV) → SBOM (Syft) → secrets (Gitleaks) → container/IaC scan (Trivy/Checkov) → licence gate → sign → push by digest → promote with rollback.
2. **Image signing:** cosign with a KMS key usable only by the CI image-signing role.
3. **Pack signing:** a separate **pack-signing service** in its own account holds a different KMS key. It calls `kms:Sign` only after the platform records **two distinct approver identities** (author excluded) for that exact pack digest. Jenkins cannot sign packs.
4. **Admission control:** Sigstore policy-controller in each cluster admits only images signed by the image-signing key identity and pulled by digest; packs are verified against the pack-signing public key at install and load.
**Alternatives.** GitHub Actions/CodePipeline (deviation from Jenkins).
**Security.** Jenkins compromise cannot produce valid packs; image admission verifies signer identity.
**Requirement impact.** NFR-MNT-05/07, NFR-SEC-10, FR-PACK-03/04.

## Amendment 1 — Interim GitHub Actions CI until Jenkins exists (approved 2026-12-05)

| Status | **Approved** 2026-12-05 by the product owner (chat: "Option 2", after the deviation and runner-minute cost were stated). This approves only the amendment; the ADR itself stays Proposed |
|---|---|
| Deviation (§72) | Interim use of GitHub Actions, listed above as an alternative. Jenkins remains the target and the system of record for release gates. |

There is no Jenkins controller yet (it arrives with increment 1.7), so pull requests on the GitHub repository had no checks.

1. **What runs.** `.github/workflows/ci.yml` runs `make bootstrap` and `make ci` (the same gates as the `Jenkinsfile`) on a GitHub-hosted `ubuntu-24.04` runner, on every pull request, on pushes to `main` and on demand. It keeps the backend and compliance-pack-sdk JUnit XML reports (without captured test output) and the SBOMs as artefacts for 14 days. Superseded pull-request runs are cancelled; `main` runs are not.
2. **Hardening.** A read-only token (`permissions: contents: read`, credentials not persisted after checkout); no repository secrets; no `pull_request_target`; no workflow expressions inside shell steps. Every action is pinned to a full commit SHA. The Gradle wrapper jar is validated (`gradle/actions/wrapper-validation`) and the Gradle distribution is checked against `distributionSha256Sum`. Exact versions of Node (26.13.1) and uv (0.13.10). Gitleaks, Trivy and Syft are pinned versions, each download checked against a SHA-256 recorded in the workflow. Semgrep is a pinned version installed with `uv`. Project dependencies come from the existing lock files (Gradle dependency locking, `uv.lock`, `package-lock.json`).
3. **Out of scope.** No image build, signing, push or promotion, and no pack signing (§2–§4 stay Jenkins and the pack-signing service only). The workflow never holds cloud credentials.
4. **Exit.** Removed, or reduced to a mirror, once the Jenkins pipeline reports status checks on the repository (increment 1.7). Branch protection then requires the Jenkins check.

**Cost.** GitHub-hosted minutes for a private repository; usage beyond the account's included minutes is billed. A full run is expected to take about 10–15 minutes (not yet measured).

**Residuals.**
- Not pinned exactly: the JDK takes the newest Temurin 25 patch release; Semgrep's own Python dependencies are not locked; `npm ci` runs package install scripts (as it does locally and in Jenkins).
- The Gradle cache is shared from `main` to pull requests; a pull request can write only its own cache scope, so the remaining risk is a compromised dependency already merged to `main`.
- The repository was made public on 2026-12-07 by the owner (the free plan enforces required checks only on public repositories). Pull requests from forks now run the workflow with the read-only token and no secrets; GitHub's default approval for first-time contributors must stay on, and write tokens or secrets must never be sent to fork pull requests.
- `main` requires the `make-ci` check (branch protection, administrators included; no force pushes or deletions). If the repository is made private again on the free plan, the requirement is no longer enforced.
- The runner downloads the Trivy vulnerability database and container images (PostgreSQL for Testcontainers) from public registries at run time; they are not pinned by digest.
- Requiring the check before merge is a repository setting (branch protection on `main`) that the owner must turn on.
- Updating a pinned action or scanner is a manual change; no update bot is configured.

## Amendment 2 — GitHub's CI builds and scans the parser image (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner, with the plan for ADR-0010 amendment 14. This approves only the amendment |
|---|---|
| Changes | Amendment 1, point 3 ("no image build") |

The job `parser-image` builds the image of the parser tasks, checks, tests and scans it, on every pull request, on `main` and weekly.
**It does not push or sign:** the workflow still has no credentials and only reads the repository. What it builds is thrown away, except for the SBOM.
Signing and promotion stay with Jenkins. It is a workflow of its own (`parser-image.yml`) because Alpine's updates stop it until the lock file follows. Merging does not
depend on it until the owner makes it a required check. GitHub stops weekly runs of a public repository after 60 days without activity.

## Amendment 3 — The container registry (approved 2026-12-26)

| Status | **Approved** 2026-12-26 by the product owner, with the plan. This approves only the amendment |
|---|---|
| Adds | Where images live, who may push, pull and delete, and rules for signing. The ADR's points 1, 2 and 4 stay |

1. **One registry in the CI account for all cells and environments,** with a copy in every region that runs a cell and in its DR region. What was
   tested is what runs, and a cell never pulls from another region. Images hold no customer data, so copies may cross geographies.
2. **Repositories are added one by one,** when their image and the role that pulls it exist. The first is `psc-parser`.
3. **Access** (`infrastructure/policies/ecr`): `psc-ci-image-pusher` and `psc-ci-image-signer` push, in the home region only.
   `psc-iac-deployer` changes settings and deletes. Everybody else is denied both, also other roles of the CI account. Named roles in the core accounts pull.
   **This does not stop an administrator of the CI account,** who could change who may take these roles, or change the replication settings, for example
   to copy an image in from an unused region. The signature check is what must stop such an image, and an organisation rule (SCP, amendment 4) limits it.
4. **Tags never move,** without exceptions. After a key rotation nothing is signed again; verifiers accept the public keys of all generations.
5. **Nothing is deleted automatically.** ECR does not know which image is running or needed for a rollback.
6. **AWS's own encryption,** and AWS's basic scan on push. Continuous rescans of deployed images need Amazon Inspector (cost), to be decided with
   the `detection` module.
7. **No signature goes to a public transparency log** (Sigstore's Rekor). It would publish our image digests and signing times, and is data egress.
   The signing step must switch it off explicitly.

**Open before the first push**
- **The SCP of the CI account** (amendment 4) attached, and its denials tried.
- **Home region, copy regions and core accounts in one reviewed file,** once the regions are decided. Until then each root states them itself, so two roots
  could both claim to be the home, or a home root could drop its copies.

**Open before the signing step is built**
- **Signature format.** Cosign's documentation says it stores signatures as OCI referrers. The documentation of the policy-controller (point 4 of the ADR)
  supports the newer bundle format for attestations only, not for plain signatures. Try both together first.
- **Fargate checks no signature.** AWS documents a check for ECS services, through a hook, and not for single tasks like the parser's. The pipeline must verify the
  signature before it gives the digest to `modules/parser`.
- **Who pushes before Jenkins exists.** GitHub's CI has no AWS access (amendments 1 and 2).
- Whether production may run what was signed for development (`infrastructure/README.md` §5).

## Amendment 4 — An organisation rule for the CI account (approved 2026-12-26)

| Status | **Approved** 2026-12-26 by the product owner, with the plan. This approves only the amendment, not attaching the rule on AWS |
|---|---|
| Adds | A service control policy (SCP) that also binds administrators and the root user of the CI account. They cannot change it, but could get around it through whatever may take the five roles, see below |

The policy is `infrastructure/policies/scp/ci-account.json`; `modules/org-guardrails` attaches it from the management account.

1. **The registry.** Only `psc-ci-image-pusher` and `psc-ci-image-signer` push. Only `psc-iac-deployer` changes repositories, replication and scan settings.
   Everybody else in the account reads. It repeats the repository policies on purpose, and also covers a repository without a policy.
2. **What we do not use is denied to everybody:** a registry policy, pull-through caches, creation templates, ECR's own signing setup, account-wide ECR
   settings, and public repositories. Each is another way in or out.
3. **ECR is closed outside the registry's regions.**
4. **Five roles change only from the management account:** the three above, `psc-key-admin` and `OrganizationAccountAccessRole`. The last is how the management
   account acts in this one, and the only exception. It gains nothing, because the management account can remove the SCP. The price is a step in
   the management account for every change to these roles.
   **Nobody inside the account can take one of the five,** so an administrator cannot go through another role. This came from the security review, after the plan.
5. **Sign-in providers** (OIDC, SAML) also change only from the management account, because Jenkins may later get its roles through one.
6. **The account cannot leave the organisation,** and must not be the management account, where SCPs have no effect.

**Condition before the first push, for the roles' trust policies.** An SCP does not see a role being taken by a service (EKS Pod Identity), from another account, or with a
sign-in provider's token. If Jenkins runs in a cluster in the CI account, whoever administers that cluster could start a program that gets the pusher's or signer's role. So no
guarded role may trust the account as a whole, an unguarded role, or a cluster or provider that administrators of the CI account control. Keeping Jenkins'
identity out of their reach, for example in an account of its own, is to be decided with Jenkins.

**Ways that are left to take the four `psc-` roles:** a named role in another account, or a sign-in provider that administrators of the CI account do not control. That includes
people: somebody signed in to the CI account, also through IAM Identity Center, cannot switch to `psc-key-admin` or `psc-iac-deployer`. The way must exist before the first apply of
the CI account's keys or of the registry.

**What it does not stop**
- Closing the account, which its root user may be able to do. ADR-0014 amendment 1 denies it for every platform account; whether that stops the root user is to be tried. Alarm C-02 is specified to report it.
- Whoever controls Jenkins, `psc-iac-deployer` or `psc-key-admin`: these roles keep their power. The signature check must stop a bad image.
- The management account itself. Access to it must be very small, and alarm C-02 must exist.
- AWS's service-linked roles, so replication keeps working, and principals of other accounts, which the repository policies refuse.

**To check first:** AWS creates `OrganizationAccountAccessRole` only in accounts created inside the organisation. With AWS Control Tower, or an
invited account, the exception must name another role, or nobody could change the five roles while the SCP is attached.
