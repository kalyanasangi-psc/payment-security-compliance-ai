---
name: pack-validate
description: Validate a compliance pack (schemas, cross-references, rule regression).
---

1. Build the CLI once: `cd compliance-pack-sdk && ../backend/gradlew -q installDist`.
2. Run `compliance-pack-sdk/build/install/psc-pack/bin/psc-pack test compliance-packs/<pack>` (schemas, cross-references, source register, approvals, CEL lint and every regression case). Exit 0 = pass, 1 = issues (JSON report on stdout), 2 = environment error.
3. Run `psc-pack compat compliance-packs/<pack>` for platform API and rules-runtime ranges.
4. For all synthetic packs at once: `make packs`.
Only synthetic packs may be authored while B-01/B-02 are open; never add licensed text.
