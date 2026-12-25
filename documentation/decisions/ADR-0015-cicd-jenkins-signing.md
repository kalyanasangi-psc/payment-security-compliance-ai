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
