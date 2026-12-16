#!/usr/bin/env bash
# Local, throw-away certificate authority for the internal mTLS listeners (increment 1.7 L4).
# Development and tests only: synthetic subjects, keys generated on this machine, nothing to commit.
# Production uses AWS Private CA in general-purpose mode (ADR-0018 amendment 2); see README.md.
#
#   test-ca.sh init   <dir>                      create the CA (EC P-256) and an empty CRL
#   test-ca.sh issue  <dir> <name> <subject-dn>  issue a client certificate (clientAuth) <name>
#   test-ca.sh revoke <dir> <name>               revoke <name> and publish a new CRL
#   test-ca.sh crl    <dir> [hours]              publish a new CRL (default next update: 24 h)
#
# Outputs in <dir>: ca.crt.pem, ca.crl (DER, what psc.pipeline.crl / psc.tools.crl read),
# <name>.crt.pem and <name>.key.pem. <dir> must not be inside the repository.
set -euo pipefail
umask 077

die() { echo "test-ca: $*" >&2; exit 1; }
[[ $# -ge 2 ]] || die "usage: test-ca.sh init|issue|revoke|crl <dir> ..."
cmd=$1 dir=$2
shift 2

[[ $dir =~ ^[A-Za-z0-9/._-]+$ ]] || die "the CA directory may contain only letters, digits and / . _ -"
# Refuse any git work tree (this checkout, another worktree or the main checkout) before creating anything.
parent=$dir
while [[ ! -d $parent ]]; do parent=$(dirname "$parent"); done
if git -C "$parent" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  die "keep the CA outside any git work tree ($dir)"
fi
mkdir -p "$dir"
chmod 700 "$dir"
dir=$(cd "$dir" && pwd -P)

config() {
  cat > "$dir/ca.cnf" <<CNF
[ ca ]
default_ca = local
[ local ]
dir = $dir
database = \$dir/index.txt
new_certs_dir = \$dir/issued
certificate = \$dir/ca.crt.pem
private_key = \$dir/ca.key.pem
serial = \$dir/serial
crlnumber = \$dir/crlnumber
default_md = sha256
default_days = 1
default_crl_hours = 24
policy = anything
unique_subject = no
copy_extensions = none
[ anything ]
commonName = supplied
organizationalUnitName = optional
organizationName = optional
[ client ]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature
extendedKeyUsage = clientAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
[ crl ]
authorityKeyIdentifier = keyid
CNF
}

publish() {
  local hours=${1:-24}
  [[ $hours =~ ^[0-9]+$ ]] && (( hours >= 1 && hours <= 168 )) || die "hours must be 1 to 168"
  openssl ca -batch -config "$dir/ca.cnf" -gencrl -crlhours "$hours" -crlexts crl -out "$dir/ca.crl.pem" 2>"$dir/openssl.log" || { cat "$dir/openssl.log" >&2; exit 1; }
  openssl crl -in "$dir/ca.crl.pem" -outform DER -out "$dir/ca.crl.tmp"
  mv "$dir/ca.crl.tmp" "$dir/ca.crl"
}

case "$cmd" in
  init)
    [[ -e "$dir/ca.key.pem" ]] && die "a CA already exists in $dir"
    mkdir -p "$dir/issued"
    : > "$dir/index.txt"
    openssl rand -hex 16 > "$dir/serial"
    echo 1000 > "$dir/crlnumber"
    config
    openssl ecparam -name prime256v1 -genkey -noout -out "$dir/ca.key.pem"
    openssl req -new -x509 -sha256 -days 7 -key "$dir/ca.key.pem" -out "$dir/ca.crt.pem" \
      -subj "/O=PSC Test/CN=psc-local-test-ca" \
      -addext "basicConstraints=critical,CA:TRUE,pathlen:0" \
      -addext "keyUsage=critical,keyCertSign,cRLSign"
    publish
    echo "test-ca: CA and empty CRL in $dir"
    ;;
  issue)
    [[ $# -eq 2 ]] || die "usage: test-ca.sh issue <dir> <name> <subject-dn>"
    name=$1 subject=$2
    [[ $name =~ ^[a-z0-9-]+$ ]] || die "name must be lower-case letters, digits and dashes"
    openssl ecparam -name prime256v1 -genkey -noout -out "$dir/$name.key.pem"
    openssl req -new -key "$dir/$name.key.pem" -subj "$subject" -out "$dir/$name.csr.pem"
    openssl ca -batch -config "$dir/ca.cnf" -extensions client -in "$dir/$name.csr.pem" \
      -out "$dir/$name.crt.pem" -notext 2>"$dir/openssl.log" || { cat "$dir/openssl.log" >&2; exit 1; }
    rm -f "$dir/$name.csr.pem"
    echo "test-ca: issued $dir/$name.crt.pem"
    ;;
  revoke)
    [[ $# -eq 1 ]] || die "usage: test-ca.sh revoke <dir> <name>"
    [[ $1 =~ ^[a-z0-9-]+$ ]] || die "name must be lower-case letters, digits and dashes"
    openssl ca -batch -config "$dir/ca.cnf" -revoke "$dir/$1.crt.pem" -crl_reason keyCompromise 2>"$dir/openssl.log" || { cat "$dir/openssl.log" >&2; exit 1; }
    publish
    echo "test-ca: revoked $1; new CRL $dir/ca.crl"
    ;;
  crl)
    publish "${1:-24}"
    echo "test-ca: new CRL $dir/ca.crl"
    ;;
  *) die "unknown command $cmd" ;;
esac
