#!/usr/bin/env bash
# Runs the product on this machine with synthetic data (`make local`). Everything listens on
# 127.0.0.1 only. Images come from compose.yaml, the single source of their digests.
#
#   local.sh start   start all, load the sample data, wait; Ctrl+C stops Core and the portal
#   local.sh stop    stop the containers; the data stays
#   local.sh reset   delete the local database, uploaded files and keys, after asking
#   local.sh check   the same start with a throw-away database, then check.py; only the logs of a
#                    failure stay
set -euo pipefail
umask 077

cd "$(dirname "$0")/../.."
ROOT=$PWD
export PATH="/opt/homebrew/bin:$PATH"
JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null || true)}
export JAVA_HOME
CMD=${1:-start}
NAME=psc-local
if [[ $CMD == check ]]; then NAME=psc-local-check; fi
# Outside the checkout: it holds a private key, and all checkouts of this machine share one database.
STATE=$HOME/.local/state/$NAME
KEY_ID=local-1
OPERATOR=email:local.operator@ops.example.test
PIDS=()

say() { printf '\n== %s\n' "$*"; }
die() { echo "make local: $*" >&2; exit 1; }
image() { awk -v s="  $1:" '$0==s{f=1;next} f&&/image:/{print $2;exit}' compose.yaml; }
running() { [[ $(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null) == true ]]; }
sql() { docker exec -i "$NAME-db" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d psc "$@"; }

remove_containers() { docker rm -f "$NAME-db" "$NAME-signin" "$NAME-clamav" >/dev/null 2>&1 || true; }

need_docker() { docker info >/dev/null 2>&1 || die "Docker is not running (start it with: colima start)"; }

wipe() {
  remove_containers
  docker volume rm "$NAME-db" >/dev/null 2>&1 || true
  # The key goes last: a database without its key cannot be used.
  [[ -z $(docker volume ls -q --filter "name=^$NAME-db\$") ]] || die "the volume $NAME-db could not be deleted"
  rm -rf "$STATE/keys" "$STATE/packs" "$STATE/evidence" "$STATE/tls" "$STATE/upload.key"
}

stop_programs() {
  local i
  # The last one started goes first: the evidence service must not see Core disappear.
  for ((i = ${#PIDS[@]} - 1; i >= 0; i--)); do
    kill "${PIDS[i]}" 2>/dev/null || true
    wait "${PIDS[i]}" 2>/dev/null || true
  done
  PIDS=()
}

finish() {
  local code=$?
  trap - EXIT
  stop_programs
  if [[ $CMD == check ]]; then
    wipe
    if [[ $code == 0 ]]; then rm -rf "$STATE"; fi
  fi
  exit "$code"
}

wait_for() { # what, seconds, log, command...
  local what=$1 seconds=$2 log=$3 end pid
  shift 3
  end=$((SECONDS + seconds))
  until "$@" >/dev/null 2>&1; do
    for pid in ${PIDS[@]+"${PIDS[@]}"}; do
      kill -0 "$pid" 2>/dev/null || { tail -n 30 "$log" >&2; die "$what stopped; full log: $log"; }
    done
    ((SECONDS < end)) || { tail -n 30 "$log" >&2; die "$what did not start in ${seconds}s; log: $log"; }
    sleep 1
  done
}

check_machine() {
  local tool port
  for tool in docker node npm python3 curl lsof uv openssl; do
    command -v "$tool" >/dev/null || die "$tool is missing"
  done
  [[ -x $JAVA_HOME/bin/java ]] || die "Java 25 is missing"
  need_docker
  [[ -d frontend/node_modules/playwright-core ]] || (cd frontend && npm ci --no-fund --no-audit)
  if [[ $CMD == check ]] && { running psc-local-db || running psc-local-signin || running psc-local-clamav; }; then
    die "stop the local product first (make local-stop)"
  fi
  for port in 5432 8090 3310 8080 8081 8082 8085 5173; do
    if [[ $port == 5432 ]] && running "$NAME-db"; then continue; fi
    if [[ $port == 8090 ]] && running "$NAME-signin"; then continue; fi
    if [[ $port == 3310 ]] && running "$NAME-clamav"; then continue; fi
    if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
      die "port $port is in use by another program"
    fi
  done
}

start_containers() {
  mkdir -p "$STATE"
  if ! running "$NAME-db"; then
    docker rm -f "$NAME-db" >/dev/null 2>&1 || true
    docker run -d --name "$NAME-db" -p 127.0.0.1:5432:5432 -e POSTGRES_PASSWORD=local-superuser-only \
      -v "$NAME-db:/var/lib/postgresql" \
      -v "$ROOT/backend/src/test/resources/db/init:/docker-entrypoint-initdb.d:ro" \
      "$(image postgres)" >/dev/null
  fi
  # Always new, so that a changed sign-in page is used.
  docker rm -f "$NAME-signin" >/dev/null 2>&1 || true
  docker run -d --name "$NAME-signin" -p 127.0.0.1:8090:8080 \
    -e JSON_CONFIG='{"interactiveLogin":true,"loginPagePath":"/local/login.html"}' \
    -v "$ROOT/tools/local/login.html:/local/login.html:ro" "$(image oidc)" >/dev/null
  if ! running "$NAME-clamav"; then
    docker rm -f "$NAME-clamav" >/dev/null 2>&1 || true
    # The signatures of the pinned image: nothing is fetched. Loading them takes the longest.
    docker run -d --name "$NAME-clamav" -p 127.0.0.1:3310:3310 -e CLAMAV_NO_FRESHCLAMD=true \
      -v "$ROOT/evidence-collection/clamav/clamd.conf:/etc/clamav/clamd.conf:ro" "$(image clamav)" >/dev/null
  fi
  # Over TCP: while the image runs its init scripts the server answers only on the socket.
  wait_for "the database" 90 /dev/null docker exec "$NAME-db" \
    pg_isready -h 127.0.0.1 -U postgres -d psc
  wait_for "the sign-in" 60 /dev/null \
    curl -fsS http://localhost:8090/local/.well-known/openid-configuration
}

load_settings() {
  set -a
  # shellcheck source=/dev/null
  source tools/local/core.env
  PSC_PACK_ARTIFACT_DIR=$STATE/packs
  PSC_PACK_TRUSTED_KEYS=$STATE/keys/trusted-keys.json
  PSC_PACKS_ARTIFACT_DIR=$PSC_PACK_ARTIFACT_DIR
  PSC_PACKS_TRUSTED_KEYS=$PSC_PACK_TRUSTED_KEYS
  PSC_PIPELINE_TRUST_STORE=$STATE/tls/trust.p12
  PSC_PIPELINE_KEY_STORE=$STATE/tls/core.p12
  PSC_PIPELINE_TRUST_STORE_PASSWORD=$STORE_PASSWORD
  PSC_PIPELINE_KEY_STORE_PASSWORD=$STORE_PASSWORD
  PSC_EVIDENCE_LOCALUPLOAD_KEYFILE=$STATE/upload.key
  # The cleaned files only; originals are in another folder beside it.
  PSC_EVIDENCE_LOCALCONTENT_DIRECTORY=$STATE/evidence/evidence
  PSC_PACKS_SOURCE_REGISTER=$ROOT/compliance-packs/source-register.json
  set +a
}

build() {
  (cd compliance-pack-sdk && ../backend/gradlew --quiet installDist)
  (cd backend && ./gradlew --quiet bootJar)
  (cd frontend && npm run --silent build)
  (cd evidence-collection && uv sync --quiet --frozen)
}

signing_key() {
  local bin=compliance-pack-sdk/build/install/psc-pack/bin
  mkdir -p "$STATE/packs"
  if [[ ! -f $STATE/keys/$KEY_ID.private ]]; then
    "$bin/psc-pack-sign" keygen "$STATE/keys" "$KEY_ID" >/dev/null
  fi
  printf '{"keys":[{"keyId":"%s","publicKey":"%s"}]}\n' "$KEY_ID" "$(cat "$STATE/keys/$KEY_ID.public")" \
    >"$STATE/keys/trusted-keys.json"
}

certificate() { # name, usage; signed by the CA of this start
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$1.key" -out "$1.csr" \
    -subj "/O=PSC Local/OU=pipeline/CN=psc-$1"
  printf '%s\n' "basicConstraints=critical,CA:false" "keyUsage=critical,digitalSignature" \
    "extendedKeyUsage=$2" "subjectAltName=IP:127.0.0.1" >"$1.ext"
  openssl x509 -req -in "$1.csr" -CA ca.pem -CAkey ca.key -set_serial "0x$(openssl rand -hex 8)" \
    -days 90 -sha256 -extfile "$1.ext" -out "$1.pem"
}

# Core and each stage of the evidence service prove who they are (INTERNAL_PIPELINE_CONTRACT). New at
# every start, so nothing expires; the key that signs them is deleted at once.
certificates() {
  local name
  STORE_PASSWORD=$(openssl rand -hex 16)
  export STORE_PASSWORD
  rm -rf "$STATE/tls"
  mkdir -p "$STATE/tls"
  local made=0
  set +e # a failure inside must end the subshell, which bash ignores before `||`
  (
    set -e
    cd "$STATE/tls"
    trap 'rm -f ca.key core.key ./*.csr ./*.ext' EXIT
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout ca.key -out ca.pem -days 90 \
      -sha256 -subj "/O=PSC Local/CN=psc-local-pipeline-ca" -addext "keyUsage=critical,keyCertSign,cRLSign"
    certificate core serverAuth
    for name in scanner parser dlp sweeper; do certificate "$name" clientAuth; done
    openssl pkcs12 -export -inkey core.key -in core.pem -certfile ca.pem -name core -out core.p12 \
      -passout env:STORE_PASSWORD
    "$JAVA_HOME/bin/keytool" -importcert -noprompt -alias pipeline-ca -file ca.pem -keystore trust.p12 \
      -storetype PKCS12 -storepass:env STORE_PASSWORD
  ) >"$STATE/tls.log" 2>&1
  made=$?
  set -e
  ((made == 0)) || die "the certificates could not be made; log: $STATE/tls.log"
  [[ -s $STATE/upload.key ]] || openssl rand -hex 32 >"$STATE/upload.key"
}

operator() {
  (cd backend && ./gradlew --quiet packOperator --args="$*") ||
    die "the pack command '$1' was refused"
}

install_packs() {
  local bin=compliance-pack-sdk/build/install/psc-pack/bin pack out version sha bundle stored tenant
  operator sync-sources --file ../compliance-packs/source-register.json --operator "$OPERATOR"
  for pack in sds-1 sds-2; do
    out=$("$bin/psc-pack" bundle "compliance-packs/$pack" --out "$STATE/packs" 2>/dev/null)
    read -r version sha < <(python3 -I -c '
import json, sys
manifest = json.load(open(sys.argv[1]))
print(manifest["packVersion"], json.loads(sys.argv[2])["sha256"])' "compliance-packs/$pack/manifest.json" "$out")
    stored=$(sql -At -c "SELECT bundle_sha256 || ' ' || signing_key_id FROM psc.pack_version
      WHERE pack_id = '$pack' AND pack_version = '$version'")
    if [[ -z $stored ]]; then
      bundle=$(ls "$STATE/packs/"*"$pack"*"$version"* | grep -v '\.sig$')
      "$bin/psc-pack-sign" sign "$bundle" "$STATE/keys" "$KEY_ID" >/dev/null
      operator install --pack "$pack" --version "$version" --sha256 "$sha" --operator "$OPERATOR"
    elif [[ $stored != "$sha $KEY_ID" ]]; then
      die "the sample pack $pack changed since it was installed; run: make local-reset"
    fi
    for tenant in 10000000-0000-4000-8000-000000000001 20000000-0000-4000-8000-000000000001; do
      if [[ -z $(sql -At -c "SELECT 1 FROM psc.pack_entitlement
          WHERE tenant_id = '$tenant' AND pack_id = '$pack'") ]]; then
        operator entitle --tenant "$tenant" --pack "$pack" --operator "$OPERATOR"
      fi
    done
  done
}

start() {
  trap finish EXIT
  trap 'exit 130' INT TERM
  check_machine
  # The packs in the database are signed with this key: one without the other cannot be used.
  if docker volume inspect "$NAME-db" >/dev/null 2>&1 && [[ ! -f $STATE/keys/$KEY_ID.private ]]; then
    die "the local database exists but its signing key does not; run: make local-reset"
  fi
  say "Building"
  build
  signing_key
  certificates
  load_settings
  say "Starting the database, the sign-in and the virus scanner"
  start_containers
  say "Starting Core"
  "$JAVA_HOME/bin/java" -jar backend/build/libs/core-0.1.0-SNAPSHOT.jar >"$STATE/core.log" 2>&1 &
  PIDS+=($!)
  wait_for "Core" 120 "$STATE/core.log" curl -fsS http://127.0.0.1:8080/actuator/health
  say "Loading the sample data"
  sql <tools/local/seed.sql >/dev/null
  install_packs
  say "Starting the evidence service (the virus scanner needs up to two minutes)"
  wait_for "the virus scanner" 300 /dev/null docker exec "$NAME-clamav" clamdscan --ping 1
  mkdir -p "$STATE/evidence"
  evidence-collection/.venv/bin/python -I -m psc_evidence.pipeline.local_service --state "$STATE/evidence" \
    --tls "$STATE/tls" --upload-key "$STATE/upload.key" >"$STATE/evidence.log" 2>&1 &
  PIDS+=($!)
  wait_for "the evidence service" 60 "$STATE/evidence.log" curl -fsS http://127.0.0.1:8085/health
  say "Starting the portal"
  (cd frontend && exec node node_modules/vite/bin/vite.js preview) >"$STATE/portal.log" 2>&1 &
  PIDS+=($!)
  wait_for "the portal" 30 "$STATE/portal.log" curl -fsS http://127.0.0.1:5173/
}

case $CMD in
  start)
    start
    printf '\nReady: open http://localhost:5173 in Chrome, Edge or Firefox.\nLogs: %s. Ctrl+C stops.\n' "$STATE"
    while kill -0 "${PIDS[0]}" 2>/dev/null && kill -0 "${PIDS[1]}" 2>/dev/null &&
      kill -0 "${PIDS[2]}" 2>/dev/null; do sleep 2; done
    die "Core, the evidence service or the portal stopped; see the logs in $STATE"
    ;;
  check)
    need_docker
    wipe
    start
    say "Checking"
    python3 -I tools/local/check.py
    if [[ -d "/Applications/Google Chrome.app" ]] || command -v google-chrome >/dev/null; then
      node tools/local/browser.mjs
    else
      die "Google Chrome is needed for the browser check"
    fi
    ;;
  stop)
    need_docker
    remove_containers
    ! running "$NAME-db" && ! running "$NAME-signin" && ! running "$NAME-clamav" ||
      die "a container could not be stopped"
    echo "Stopped. The data stays; make local continues with it."
    ;;
  reset)
    need_docker
    if lsof -nP -iTCP:8080 -sTCP:LISTEN >/dev/null 2>&1; then die "stop make local first (Ctrl+C)"; fi
    read -r -p "Delete the local database (everything entered on this machine) and its signing key,
and every file uploaded here? [y/N] " answer
    [[ $answer == y ]] || { echo "Nothing deleted."; exit 0; }
    wipe
    echo "Deleted. make local starts anew."
    ;;
  *) die "usage: local.sh start|stop|reset|check" ;;
esac
