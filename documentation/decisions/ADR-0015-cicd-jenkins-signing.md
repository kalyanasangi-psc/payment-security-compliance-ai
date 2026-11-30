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
