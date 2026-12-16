#!/usr/bin/env bash
# Self-test of test-ca.sh (run by make infra-check): issue two client certificates, revoke one,
# and check with OpenSSL that the CRL refuses exactly that one and carries a rising CRL number.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
work=$(mktemp -d "${TMPDIR:-/tmp}/psc-test-ca.XXXXXX")
trap 'rm -rf "$work"' EXIT
ca="$here/test-ca.sh"
"$ca" init "$work" >/dev/null
"$ca" issue "$work" scanner "/O=PSC Test/OU=pipeline/CN=psc-scanner" >/dev/null
"$ca" issue "$work" dlp "/O=PSC Test/OU=pipeline/CN=psc-dlp" >/dev/null
first=$(openssl crl -inform DER -in "$work/ca.crl" -noout -crlnumber | cut -d= -f2)
"$ca" revoke "$work" scanner >/dev/null
second=$(openssl crl -inform DER -in "$work/ca.crl" -noout -crlnumber | cut -d= -f2)
[[ $((16#${second#0x})) -gt $((16#${first#0x})) ]] || { echo "selftest: CRL number did not rise"; exit 1; }
openssl crl -inform DER -in "$work/ca.crl" -out "$work/crl.pem"
check() { openssl verify -crl_check -CAfile "$work/ca.crt.pem" -CRLfile "$work/crl.pem" "$work/$1.crt.pem" >/dev/null 2>&1; }
check dlp || { echo "selftest: an unrevoked certificate was refused"; exit 1; }
if check scanner; then echo "selftest: a revoked certificate was accepted"; exit 1; fi
openssl crl -inform DER -in "$work/ca.crl" -noout -nextupdate >/dev/null
echo "test-ca selftest: revoked certificate refused, other accepted, CRL number $first -> $second"
