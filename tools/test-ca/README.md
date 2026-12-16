# Local test CA (increment 1.7 L4)

`test-ca.sh` is a throw-away certificate authority for running Core's internal mTLS listeners
locally with certificate revocation:

- the pipeline listener (8082): scanner, parser and DLP stage certificates;
- the tool listener (8083): the AI service certificate.

It needs only OpenSSL, uses synthetic subjects, and refuses to write inside the repository.
Nothing it creates is committed. In production the CA is AWS Private CA in general-purpose mode
with a complete CRL (ADR-0018 amendment 2, approved 2026-12-16).

```bash
tools/test-ca/test-ca.sh init   /tmp/psc-ca
tools/test-ca/test-ca.sh issue  /tmp/psc-ca scanner "/O=PSC Test/OU=pipeline/CN=psc-scanner"
tools/test-ca/test-ca.sh revoke /tmp/psc-ca scanner
```

Core reads the DER CRL `/tmp/psc-ca/ca.crl` through `PSC_PIPELINE_CRL` or `PSC_TOOLS_CRL`. It
re-reads the file when it changes, and at least every 5 minutes, comparing contents by SHA-256;
it checks at most every 30 s. The CRL rules are in INTERNAL_PIPELINE_CONTRACT §1:

- a revoked certificate is refused;
- once the CRL is past its next update plus `PSC_INTERNAL_TLS_CRL_GRACE` (default 1 h, at most
  24 h), or older than `PSC_INTERNAL_TLS_CRL_MAX_AGE` (default 1 day), every certificate is
  refused with 503;
- a replacement that would go backwards or is malformed is refused, and the last good CRL is kept.

Outside the `local` and `test` profiles the CRL setting is required. The script refuses to run
inside any git work tree, keeps the CA directory private (0700) and validates its inputs.

`selftest.sh` runs in `make infra-check`. It issues two certificates, revokes one, and checks
with `openssl verify -crl_check` that the CRL refuses exactly that one and that the CRL number
rises. The Java side is covered by `CrlRevocationTest`, the listener tests,
`PipelineIntakeTest` (a revoked scanner certificate is refused over TLS and audited) and the
tool abuse suite (case `certificate-revoked`, gate #16).
