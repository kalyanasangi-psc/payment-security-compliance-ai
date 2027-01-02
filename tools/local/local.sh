#!/usr/bin/env bash
# Runs the product on this machine with synthetic data (`make local`). Everything listens on
# 127.0.0.1 only. Images come from compose.yaml, the single source of their digests.
#
#   local.sh start   start all, load the sample data, wait; Ctrl+C stops Core and the portal
#   local.sh stop    stop the containers; the data stays
#   local.sh reset   delete the local database, uploaded files and keys, after asking
#   local.sh audit   check that nobody changed the audit since it was sealed; only reads
#   local.sh check   the same start with a throw-away database, then check.py; only the logs of a
#                    failure stay
#
# demo, demo-stop, demo-reset and demo-check do the same for the guided demonstration: an invented
# pilot company with its own database, files and keys (tools/local/demo/GUIDE.md). Both use the same
# ports, so only one runs at a time; neither ever opens the data of the other.
#
# The AI service runs with a simulated model, at no cost. `make local AI=claude` uses Claude through
# Anthropic's API instead: with synthetic data only, and at most $50 a month (README).
set -euo pipefail
umask 077

cd "$(dirname "$0")/../.."
ROOT=$PWD
export PATH="/opt/homebrew/bin:$PATH"
JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null || true)}
export JAVA_HOME
CMD=${1:-start}
NAME=psc-local
MAKE=local
SAMPLE=tools/local
TENANTS=(10000000-0000-4000-8000-000000000001 20000000-0000-4000-8000-000000000001)
if [[ $CMD == demo* ]]; then
  NAME=psc-demo
  MAKE=demo
  SAMPLE=tools/local/demo
  TENANTS=(40000000-0000-4000-8000-000000000001)
  CMD=${CMD#demo}
  CMD=${CMD#-}
  CMD=${CMD:-start}
fi
if [[ $CMD == check ]]; then NAME=$NAME-check; fi
# Outside the checkout: it holds a private key, and all checkouts of this machine share one database.
STATE=$HOME/.local/state/$NAME
KEY_ID=local-1
OPERATOR=email:local.operator@ops.example.test
PIDS=()
AI=${PSC_LOCAL_AI:-simulated}
# A check and a demonstration never cost money, and send nothing anywhere.
if [[ $CMD == check || $MAKE == demo ]]; then AI=simulated; fi
AI_KEY=$HOME/.config/psc-local/anthropic.key
# Beside the state folders, not inside: deleting the local data must not forget what was spent.
AI_SPEND=$HOME/.local/state/psc-ai-spend.json

say() { printf '\n== %s\n' "$*"; }
die() { echo "make $MAKE: $*" >&2; exit 1; }
image() { awk -v s="  $1:" '$0==s{f=1;next} f&&/image:/{print $2;exit}' compose.yaml; }
running() { [[ $(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null) == true ]]; }
sql() { docker exec -i "$NAME-db" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d psc "$@"; }

remove_containers() {
  docker rm -f "$NAME-db" "$NAME-signin" "$NAME-clamav" >/dev/null 2>&1 || true
  remove_testing
}

# The practice website and whatever a security test left behind; only what carries our name.
remove_testing() {
  local left
  left=$(docker ps -aq --filter "label=psc.testing=$NAME")
  # shellcheck disable=SC2086 # several ids
  docker rm -f "$NAME-practice" $left >/dev/null 2>&1 || true
  left=$(docker network ls -q --filter "label=psc.testing=$NAME")
  # shellcheck disable=SC2086
  docker network rm "$NAME-practice" $left >/dev/null 2>&1 || true
}

need_docker() { docker info >/dev/null 2>&1 || die "Docker is not running (start it with: colima start)"; }

wipe() {
  remove_containers
  docker volume rm "$NAME-db" >/dev/null 2>&1 || true
  # The key goes last: a database without its key cannot be used.
  [[ -z $(docker volume ls -q --filter "name=^$NAME-db\$") ]] || die "the volume $NAME-db could not be deleted"
  rm -rf "$STATE/keys" "$STATE/packs" "$STATE/evidence" "$STATE/tls" "$STATE/upload.key" "$STATE/ai" "$STATE/emails" \
    "$STATE/testing" "$STATE/audit"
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

all_running() {
  local pid
  for pid in "${PIDS[@]}"; do kill -0 "$pid" 2>/dev/null || return 1; done
}

finish() {
  local code=$?
  trap - EXIT
  stop_programs
  remove_testing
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
  local tool port other
  for tool in docker node npm python3 curl lsof uv openssl; do
    command -v "$tool" >/dev/null || die "$tool is missing"
  done
  [[ -x $JAVA_HOME/bin/java ]] || die "Java 25 is missing"
  case $AI in
    simulated) ;;
    claude)
      [[ -f $AI_KEY ]] || die "AI=claude needs your API key in the file $AI_KEY (README, \"Running it locally\")"
      ;;
    *) die "AI must be claude or left out" ;;
  esac
  need_docker
  [[ -d frontend/node_modules/playwright-core ]] || (cd frontend && npm ci --no-fund --no-audit)
  if [[ $CMD == check && $MAKE == local ]] && ! docker image inspect "$(zap_image)" >/dev/null 2>&1; then
    die "the check runs a real test with ZAP; load it once with: make testing-zap"
  fi
  for other in psc-local psc-demo; do
    if [[ $other != "$NAME" ]] && { running "$other-db" || running "$other-signin" || running "$other-clamav"; }; then
      die "${other#psc-} is running and uses the same ports; stop it first (Ctrl+C, then make ${other#psc-}-stop; its data stays)"
    fi
  done
  for port in 5432 8090 3310 8080 8081 8082 8083 8085 8086 8091 8092 8093 5173; do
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
    -v "$ROOT/$SAMPLE/login.html:/local/login.html:ro" "$(image oidc)" >/dev/null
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

# The seals of the audit belong to exactly one database: the server gives each a number of its own when
# it is made. So a new database never meets the seals of an old one, whatever happened to the files.
seal_folder() {
  local id
  id=$(sql -At -c "SELECT system_identifier FROM pg_control_system()")
  [[ $id =~ ^[0-9]{10,20}$ ]] || die "the database has no identifier"
  printf '%s/audit/%s' "$STATE" "$id"
}

verify_audit() { # the folder of the seals
  (cd backend && PSC_DB_URL=jdbc:postgresql://127.0.0.1:5432/psc \
    PSC_DB_AUDIT_VERIFIER_PASSWORD=psc_audit_verifier_local_only PSC_AUDIT_ANCHOR_DIR=$1 \
    ./gradlew --quiet auditVerify)
}

# The throw-away database only: the seals must exist, hold, and show a change made past the product.
check_audit() {
  local seals
  seals=$(seal_folder)
  wait_for "the first seal of the audit" 150 "$STATE/core.log" \
    bash -c "find '$seals/chains' -name '*.json' | grep -q ."
  verify_audit "$seals" || die "the audit does not match its seals"
  # The folder of another database: none of these seals is in it.
  mkdir -p "$STATE/audit/1"
  if verify_audit "$STATE/audit/1" >"$STATE/audit.log" 2>&1; then die "the seals of another database were accepted"; fi
  grep -q '"status":"mismatch"' "$STATE/audit.log" || die "the check with another folder did not finish"
  sql -c "SET session_replication_role = replica;
    UPDATE psc.platform_audit_event SET action = 'changed' WHERE seq =
      (SELECT min(seq) FROM psc.platform_audit_event)"
  if verify_audit "$seals" >"$STATE/audit.log" 2>&1; then die "a changed audit entry was not noticed"; fi
  grep -q '"status":"mismatch"' "$STATE/audit.log" || die "the check of the changed audit did not finish"
  echo "ok   the audit is sealed, and a changed entry is noticed"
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
  PSC_TOOLS_TRUST_STORE=$PSC_PIPELINE_TRUST_STORE
  PSC_TOOLS_KEY_STORE=$PSC_PIPELINE_KEY_STORE
  PSC_TOOLS_TRUST_STORE_PASSWORD=$STORE_PASSWORD
  PSC_TOOLS_KEY_STORE_PASSWORD=$STORE_PASSWORD
  PSC_AGENT_RUNTIME_TRUST_STORE=$PSC_PIPELINE_TRUST_STORE
  PSC_AGENT_RUNTIME_KEY_STORE=$STATE/tls/runtime.p12
  PSC_AGENT_RUNTIME_TRUST_STORE_PASSWORD=$STORE_PASSWORD
  PSC_AGENT_RUNTIME_KEY_STORE_PASSWORD=$STORE_PASSWORD
  PSC_AGENT_RUNTIME_CERTIFICATE_THUMBPRINT=$(openssl x509 -in "$STATE/tls/ai-orchestrator.pem" -outform DER |
    openssl dgst -sha256 -binary | base64 | tr '+/' '-_' | tr -d '=\n')
  PSC_AGENTRUNTIME_MODE=$([[ $AI == claude ]] && echo real || echo simulated)
  PSC_TESTING_JOB_PUBLIC_KEY=$(sed '/^-/d' "$STATE/tls/test-jobs.pem" | tr -d '\n')
  PSC_TESTING_CHECK_IMAGE=$(docker image inspect psc-testing-inside --format '{{.Id}}')
  PSC_TESTING_ZAP_LOADED=$(docker image inspect "$(zap_image)" >/dev/null 2>&1 && echo true || echo false)
  PSC_OBO_PUBLIC_KEY=$(sed '/^-/d' "$STATE/tls/obo.pem" | tr -d '\n')
  PSC_EVIDENCE_LOCALUPLOAD_KEYFILE=$STATE/upload.key
  PSC_CRYPTO_LOCAL_KEY_FILE=$STATE/keys/data.key
  # The cleaned files only; originals are in another folder beside it.
  PSC_EVIDENCE_LOCALCONTENT_DIRECTORY=$STATE/evidence/evidence
  PSC_NOTIFICATION_EMAIL_LOCALDIRECTORY=$STATE/emails
  PSC_PACKS_SOURCE_REGISTER=$ROOT/compliance-packs/source-register.json
  set +a
}

build() {
  (cd compliance-pack-sdk && ../backend/gradlew --quiet installDist)
  (cd backend && ./gradlew --quiet bootJar)
  (cd frontend && npm run --silent build)
  (cd evidence-collection && uv sync --quiet --frozen)
  (cd ai-orchestrator && uv sync --quiet --frozen)
  (cd security-testing && uv sync --quiet --frozen)
  testing_images
}

# Our own check and the practice website: Alpine and Python, about 60 MB, built once.
testing_images() {
  local one
  for one in inside practice; do
    docker build --quiet --target "$one" --tag "psc-testing-$one" --file security-testing/image/Dockerfile \
      security-testing >/dev/null || die "the image psc-testing-$one could not be built"
  done
}

# The exact image that Core's tool register names.
zap_image() {
  sed -n "s/.*image = '\(ghcr.io\/zaproxy[^']*\)'.*/\1/p" backend/src/main/resources/db/migration/V38__security_test_jobs.sql
}

signing_key() {
  local bin=compliance-pack-sdk/build/install/psc-pack/bin
  mkdir -p "$STATE/packs"
  if [[ ! -f $STATE/keys/$KEY_ID.private ]]; then
    "$bin/psc-pack-sign" keygen "$STATE/keys" "$KEY_ID" >/dev/null
  fi
  printf '{"keys":[{"keyId":"%s","publicKey":"%s"}]}\n' "$KEY_ID" "$(cat "$STATE/keys/$KEY_ID.public")" \
    >"$STATE/keys/trusted-keys.json"
  # What the chat is encrypted with. It stays with the database; `umask` keeps it to its owner.
  [[ -s $STATE/keys/data.key ]] || openssl rand -base64 32 >"$STATE/keys/data.key"
}

certificate() { # name, usage; the file is <name>.pem and the common name <name> or psc-<name>
  local cn=psc-$1
  if [[ $1 == ai-* ]]; then cn=$1; fi
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$1.key" -out "$1.csr" \
    -subj "/O=PSC Local/OU=pipeline/CN=$cn"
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
    trap 'rm -f ca.key core.key runtime.key ./*.csr ./*.ext' EXIT
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout ca.key -out ca.pem -days 90 \
      -sha256 -subj "/O=PSC Local/CN=psc-local-pipeline-ca" -addext "keyUsage=critical,keyCertSign,cRLSign"
    certificate core serverAuth
    for name in scanner parser dlp sweeper collector tester runtime ai-orchestrator; do certificate "$name" clientAuth; done
    certificate ai-server serverAuth
    openssl pkcs12 -export -inkey runtime.key -in runtime.pem -certfile ca.pem -name runtime \
      -out runtime.p12 -passout env:STORE_PASSWORD
    # The key pair of the tokens Core gives the AI service for one run.
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out obo.key
    openssl pkey -in obo.key -pubout -out obo.pem
    # The key pair of the jobs Core gives the testing service.
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out test-jobs.key
    openssl pkey -in test-jobs.key -pubout -out test-jobs.pem
    openssl pkcs12 -export -inkey core.key -in core.pem -certfile ca.pem -name core -out core.p12 \
      -passout env:STORE_PASSWORD
    "$JAVA_HOME/bin/keytool" -importcert -noprompt -alias pipeline-ca -file ca.pem -keystore trust.p12 \
      -storetype PKCS12 -storepass:env STORE_PASSWORD
  ) >"$STATE/tls.log" 2>&1
  made=$?
  set -e
  ((made == 0)) || die "the certificates could not be made; log: $STATE/tls.log"
  OBO_PRIVATE_KEY=$(sed '/^-/d' "$STATE/tls/obo.key" | tr -d '\n')
  JOB_PRIVATE_KEY=$(sed '/^-/d' "$STATE/tls/test-jobs.key" | tr -d '\n')
  rm -f "$STATE/tls/obo.key" "$STATE/tls/test-jobs.key"
  [[ -s $STATE/upload.key ]] || openssl rand -hex 32 >"$STATE/upload.key"
}

operator() {
  (cd backend && ./gradlew --quiet packOperator --args="$*") ||
    die "the pack command '$1' was refused"
}

# Its own database in the same server, encrypted with a key of its own; no variable of Core reaches it.
ai_service() {
  local ai=$STATE/ai python=$ROOT/ai-orchestrator/.venv/bin/python model=()
  mkdir -p "$ai"
  rm -f "$ai/ready.json"
  [[ -s $ai/db-password ]] || openssl rand -hex 24 >"$ai/db-password"
  [[ -s $ai/kek ]] || "$python" -I -m psc_ai_orchestrator.testing write-kek --out "$ai/kek"
  printf 'local-superuser-only' >"$ai/admin-password"
  "$python" -I -m psc_ai_orchestrator.testing init-checkpoints --host 127.0.0.1 --port 5432 \
    --admin-user postgres --admin-password-file "$ai/admin-password" --admin-database psc \
    --role-password-file "$ai/db-password" || die "the AI service's database could not be prepared"
  rm -f "$ai/admin-password"
  if [[ -f $SAMPLE/ai.json ]]; then model=(--fake-script "$ROOT/$SAMPLE/ai.json"); fi
  if [[ $AI == claude ]]; then model=(--model-key-file "$AI_KEY" --spend-file "$AI_SPEND"); fi
  "$python" -I -m psc_ai_orchestrator.testing write-config --out "$ai/ai.toml" --profile local \
    --ca "$STATE/tls/ca.pem" --server-cert "$STATE/tls/ai-server.pem" --server-key "$STATE/tls/ai-server.key" \
    --client-cert "$STATE/tls/ai-orchestrator.pem" --client-key "$STATE/tls/ai-orchestrator.key" \
    --core-subject "CN=psc-runtime,OU=pipeline,O=PSC Local" --core-host 127.0.0.1 --core-port 8083 \
    --port 8086 --obo-public-key "$STATE/tls/obo.pem" --ready-file "$ai/ready.json" \
    --checkpoint-host 127.0.0.1 --checkpoint-port 5432 --checkpoint-password-file "$ai/db-password" \
    --checkpoint-kek-file "$ai/kek" ${model[@]+"${model[@]}"}
  env -i PATH="$PATH" HOME="$HOME" "$python" -I -m psc_ai_orchestrator.server --config "$ai/ai.toml" \
    >"$STATE/ai.log" 2>&1 &
  PIDS+=($!)
  wait_for "the AI service" 60 "$STATE/ai.log" test -s "$ai/ready.json"
}

# The practice GitHub and Jenkins, and the program that reads connected systems.
collection() {
  local python=$ROOT/evidence-collection/.venv/bin/python address
  env -i PATH="$PATH" HOME="$HOME" "$python" -I tools/local/practice/server.py >"$STATE/practice.log" 2>&1 &
  PIDS+=($!)
  for address in "$PSC_COLLECTION_PRACTICE_GITHUB" "$PSC_COLLECTION_PRACTICE_JENKINS"; do
    wait_for "the practice systems" 30 "$STATE/practice.log" curl -fsS "$address/health"
  done
  env -i PATH="$PATH" HOME="$HOME" "$python" -I -m psc_evidence.collectors.service --profile local \
    --tls "$STATE/tls" --practice "$PSC_COLLECTION_PRACTICE_GITHUB" \
    --practice "$PSC_COLLECTION_PRACTICE_JENKINS" >"$STATE/collector.log" 2>&1 &
  PIDS+=($!)
  wait_for "the collector" 30 "$STATE/collector.log" grep -q "collector ready" "$STATE/collector.log"
}

# The practice website, and the program that runs permitted security tests against it. Only this program uses
# Docker for them, with fixed settings (ADR-0012 amendment 1).
testing() {
  local python=$ROOT/security-testing/.venv/bin/python
  # Its key goes in once and stays in memory.
  docker network create --internal --opt com.docker.network.bridge.gateway_mode_ipv4=isolated \
    "$NAME-practice" >/dev/null
  docker create --interactive --name "$NAME-practice" --publish "127.0.0.1:8093:8080" --read-only \
    --tmpfs /tmp:rw,noexec,nosuid,size=1m --cap-drop ALL --security-opt no-new-privileges --memory 128m \
    --pids-limit 100 psc-testing-practice >/dev/null
  docker network connect "$NAME-practice" "$NAME-practice"
  "$python" -I -c '
import json, sys
from datetime import timedelta
from psc_testing import certificates
certificate, key = certificates.make("practice.psc.test", timedelta(days=90))
with open(sys.argv[1], "w") as file:
    file.write(certificate)
print(json.dumps({"certificate": certificate + key}))' "$STATE/tls/practice.pem" |
    docker start -ai "$NAME-practice" >"$STATE/practice-website.log" 2>&1 &
  PIDS+=($!)
  wait_for "the practice website" 30 "$STATE/practice-website.log" curl -fsS http://127.0.0.1:8093/health
  mkdir -p "$STATE/testing"
  env -i PATH="$PATH" HOME="$HOME" ${DOCKER_HOST:+DOCKER_HOST="$DOCKER_HOST"} \
    "$python" -I -m psc_testing.service --profile local --instance "$NAME" --tls "$STATE/tls" \
    --key-id "$PSC_TESTING_JOB_KEY_ID" --state "$STATE/testing" --inside-image "$PSC_TESTING_CHECK_IMAGE" \
    --practice-network "$NAME-practice" --practice-container "$NAME-practice" \
    --practice-certificate "$STATE/tls/practice.pem" >"$STATE/testing.log" 2>&1 &
  PIDS+=($!)
  wait_for "the testing service" 60 "$STATE/testing.log" grep -q "testing service ready" "$STATE/testing.log"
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
      die "the sample pack $pack changed since it was installed; run: make $MAKE-reset"
    fi
    for tenant in "${TENANTS[@]}"; do
      if [[ -z $(sql -At -c "SELECT 1 FROM psc.pack_entitlement
          WHERE tenant_id = '$tenant' AND pack_id = '$pack'") ]]; then
        operator entitle --tenant "$tenant" --pack "$pack" --operator "$OPERATOR"
      fi
    done
  done
  # Which requirements of the two sample standards look at the same control.
  local library=compliance-packs/common-controls/sample.json
  read -r version sha < <(python3 -I -c '
import json, sys
print(json.load(open(sys.argv[1]))["libraryVersion"], json.loads(sys.argv[2])["sha256"])' "$library" \
    "$("$bin/psc-pack" controls "$library" --packs compliance-packs)")
  stored=$(sql -At -c "SELECT sha256 FROM psc.control_library_version
    WHERE library_id = 'sample-controls' AND library_version = '$version'")
  if [[ -z $stored ]]; then
    operator install-controls --file "../$library" --sha256 "$sha" --operator "$OPERATOR"
  elif [[ $stored != "$sha" ]]; then
    die "the sample control library changed since it was installed; run: make $MAKE-reset"
  fi
}

start() {
  trap finish EXIT
  trap 'exit 130' INT TERM
  check_machine
  # The packs in the database are signed with this key: one without the other cannot be used.
  if docker volume inspect "$NAME-db" >/dev/null 2>&1 && [[ ! -f $STATE/keys/$KEY_ID.private ]]; then
    die "the local database exists but its signing key does not; run: make $MAKE-reset"
  fi
  say "Building"
  build
  signing_key
  certificates
  load_settings
  say "Starting the database, the sign-in and the virus scanner"
  start_containers
  PSC_AUDIT_ANCHOR_DIR=$(seal_folder)
  export PSC_AUDIT_ANCHOR_DIR
  mkdir -p "$PSC_AUDIT_ANCHOR_DIR"
  say "Starting Core"
  # Only Core gets the keys that sign the runs' tokens and the test jobs.
  PSC_OBO_PRIVATE_KEY=$OBO_PRIVATE_KEY PSC_TESTING_JOB_PRIVATE_KEY=$JOB_PRIVATE_KEY "$JAVA_HOME/bin/java" -jar backend/build/libs/core-0.1.0-SNAPSHOT.jar >"$STATE/core.log" 2>&1 &
  PIDS+=($!)
  wait_for "Core" 120 "$STATE/core.log" curl -fsS http://127.0.0.1:8080/actuator/health
  say "Loading the sample data"
  sql <"$SAMPLE/seed.sql" >/dev/null
  install_packs
  if [[ -f $SAMPLE/operators.sql ]]; then sql <"$SAMPLE/operators.sql" >/dev/null; fi
  say "Starting the evidence service (the virus scanner needs up to two minutes)"
  wait_for "the virus scanner" 300 /dev/null docker exec "$NAME-clamav" clamdscan --ping 1
  mkdir -p "$STATE/evidence"
  # Uploaded files are handled here: no variable of Core, such as a password, reaches it.
  env -i PATH="$PATH" HOME="$HOME" ${TMPDIR:+TMPDIR="$TMPDIR"} ${PSC_TESSERACT:+PSC_TESSERACT="$PSC_TESSERACT"} \
    evidence-collection/.venv/bin/python -I -m psc_evidence.pipeline.local_service --state "$STATE/evidence" \
    --tls "$STATE/tls" --upload-key "$STATE/upload.key" >"$STATE/evidence.log" 2>&1 &
  PIDS+=($!)
  wait_for "the evidence service" 60 "$STATE/evidence.log" curl -fsS http://127.0.0.1:8085/health
  collection
  if [[ $PSC_TESTING_ZAP_LOADED == true ]]; then
    say "Starting the practice website and the testing service"
  else
    say "Starting the practice website and the testing service (without ZAP: make testing-zap loads it)"
  fi
  testing
  if [[ $AI == claude ]]; then
    say "Starting the AI service with Claude (Anthropic): use invented data only"
  else
    say "Starting the AI service with a simulated model"
  fi
  ai_service
  say "Starting the portal"
  (cd frontend && exec env -i PATH="$PATH" HOME="$HOME" node node_modules/vite/bin/vite.js preview) >"$STATE/portal.log" 2>&1 &
  PIDS+=($!)
  wait_for "the portal" 30 "$STATE/portal.log" curl -fsS http://127.0.0.1:5173/
}

case $CMD in
  start)
    start
    if [[ $MAKE == demo ]]; then printf '\nThe guide of the demonstration: tools/local/demo/GUIDE.md\n'; fi
    printf '\nReady: open http://localhost:5173 in Chrome, Edge or Firefox.\nPractice website for security tests: http://127.0.0.1:8093\nLogs: %s. Emails: %s. Ctrl+C stops.\n' "$STATE" "$STATE/emails"
    while all_running; do sleep 2; done
    die "one of the programs stopped; see the logs in $STATE"
    ;;
  check)
    need_docker
    wipe
    start
    say "Checking"
    if [[ $MAKE == local ]]; then python3 -I tools/local/check.py; fi
    if [[ -d "/Applications/Google Chrome.app" ]] || command -v google-chrome >/dev/null; then
      node "$SAMPLE/browser.mjs"
    else
      die "Google Chrome is needed for the browser check"
    fi
    if [[ $MAKE == local ]]; then check_audit; fi
    ;;
  audit)
    need_docker
    running "$NAME-db" || die "start make $MAKE first; the check needs its database"
    [[ -d $(seal_folder) ]] || die "nothing is sealed yet; the first seal comes a minute after make local"
    if verify_audit "$(seal_folder)"; then
      echo "The audit is unchanged since it was sealed."
    else
      die "the audit does not match its seals, see above (UNBATCHED_BACKLOG alone: entries wait for their
seal; start make local, wait two minutes and check again)"
    fi
    ;;
  stop)
    need_docker
    remove_containers
    ! running "$NAME-db" && ! running "$NAME-signin" && ! running "$NAME-clamav" ||
      die "a container could not be stopped"
    echo "Stopped. The data stays; make $MAKE continues with it."
    ;;
  reset)
    need_docker
    if lsof -nP -iTCP:8080 -sTCP:LISTEN >/dev/null 2>&1; then die "stop make local or make demo first (Ctrl+C)"; fi
    if [[ $MAKE == demo ]]; then
      echo "This is the data of the demonstration only. The data of make local stays as it is."
    fi
    read -r -p "Delete the database $NAME-db (everything entered in it) and its signing key,
and every file uploaded there? [y/N] " answer
    [[ $answer == y ]] || { echo "Nothing deleted."; exit 0; }
    wipe
    echo "Deleted. make $MAKE starts anew."
    ;;
  *) die "usage: local.sh start|stop|reset|audit|check" ;;
esac
