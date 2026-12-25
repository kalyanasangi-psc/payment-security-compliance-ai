# Endpoint policies (increment 1.7 I1, part 7)

Reviewed policies for the endpoints of the parsers' own VPC (ADR-0010 amendment 13). `modules/parser` fills the
placeholders; `ci-cd/scripts/parser_policy_lint.py` accepts exactly these statements. The policies of the core VPC's endpoints
are not written yet; `modules/network` refuses to plan without them.

| Endpoint | Allows |
|---|---|
| S3 (gateway) | Reading in the quarantine bucket and creating in the intermediate bucket, both only as `psc-parser-launcher`; reading AWS's bucket with image layers |
| `ecr.api`, `ecr.dkr` | Signing in, and pulling `psc-parser`, only as `psc-parser-execution` |

- **Why the launcher, when tasks have no role?** A signed link acts with the rights of the role that signed it.
- **`Principal: "*"` in the S3 policy.** A gateway endpoint takes a role only as a condition, which the first two statements have. The third has
  none: AWS signs the downloads of image layers itself. It allows reading from AWS's own bucket only.
  **This is an open way out** for a taken-over task that brings keys of its own (ADR-0010 amendment 13): limit it to the signing identity
  as soon as the dev account shows which one that is.
