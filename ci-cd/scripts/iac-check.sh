#!/bin/bash
# Format, validation and mocked tests of the infrastructure code (ADR-0014, D-22): make iac-check.
#
# Runs OpenTofu with an empty environment: no AWS credentials, profile, shared config or metadata
# service, so nothing here can act on an AWS account. The only network access is `init`, which
# downloads the pinned provider and checks it against the module's committed lock file. Working files
# go under build/tofu; no state is kept, because every backend is disabled and the tests mock the provider.
# The key, evidence storage, log archive, queue, registry, organisation-rule, detection, audit batcher, database setup and parser modules are also evaluated in `tofu console`, with the real provider
# plugin but no credentials, and with an empty temporary state.
set -euo pipefail

cd "$(dirname "$0")/../.."
tofu_bin="${1:-tofu}"
work="$PWD/build/tofu"
mkdir -p "$work/home" "$work/plugins"

run_tofu() { # directory, working-file name, then OpenTofu arguments
  local dir="$1" name="$2"
  shift 2
  (
    cd "$dir" || exit 1
    env -i PATH="$PATH" HOME="$work/home" \
      AWS_EC2_METADATA_DISABLED=true AWS_CONFIG_FILE=/dev/null AWS_SHARED_CREDENTIALS_FILE=/dev/null \
      TF_PLUGIN_CACHE_DIR="$work/plugins" TF_DATA_DIR="$work/$name" \
      "$tofu_bin" "$@"
  )
}

init_module() {
  run_tofu "infrastructure/modules/$1" "$1" init -backend=false -input=false -lockfile=readonly -no-color >"$work/$1.init.log" 2>&1
}

# The same version as CI (ci.yml), because formatting and tests can differ between versions.
pinned="$(sed -n 's/^  TOFU_VERSION: //p' .github/workflows/ci.yml)"
found="$(run_tofu . version version | sed -n 1p)"
if [ "$found" != "OpenTofu v$pinned" ]; then echo "OpenTofu v$pinned is required, found: $found"; exit 1; fi
# Roots have providers and state, which this script does not handle yet.
if [ -e infrastructure/live ]; then echo "infrastructure/live is not covered by iac-check.sh yet"; exit 1; fi

run_tofu . fmt fmt -check -recursive infrastructure

# One after the other: the modules share the provider cache, which is not safe for parallel writes.
modules=""
for path in infrastructure/modules/*/; do
  module="$(basename "$path")"
  modules="$modules $module"
  # One retry: the provider registry is a network dependency.
  init_module "$module" || { sleep 10; init_module "$module"; } || { cat "$work/$module.init.log"; exit 1; }
done

# The policies as a module renders them, against the reviewed templates and rules.
render_check() { # module, checking script, and for a script of several modules which one
  local script="$PWD/ci-cd/scripts/$2" which="${3:-}"
  ( cd "infrastructure/modules/$1" || exit 1
    env -i PATH="$PATH" HOME="$work/home" AWS_EC2_METADATA_DISABLED=true AWS_CONFIG_FILE=/dev/null \
      AWS_SHARED_CREDENTIALS_FILE=/dev/null TF_DATA_DIR="$work/$1" \
      python3 -I "$script" ${which:+"$which"} "$tofu_bin" console -no-color )
}

check_module() { # && throughout: set -e does not apply to a function called in a condition
  run_tofu "infrastructure/modules/$1" "$1" validate -no-color &&
    run_tofu "infrastructure/modules/$1" "$1" test -no-color &&
    case "$1" in
      kms) render_check kms kms_render_check.py ;;
      s3-evidence) render_check s3-evidence s3_render_check.py ;;
      audit-anchors) render_check audit-anchors log_archive_render_check.py anchors ;;
      trail-archive) render_check trail-archive log_archive_render_check.py trail ;;
      sqs) render_check sqs sqs_render_check.py ;;
      registry) render_check registry ecr_render_check.py ;;
      org-trail) render_check org-trail detection_render_check.py trail ;;
      guardduty) render_check guardduty detection_render_check.py guardduty ;;
      security-hub) render_check security-hub detection_render_check.py checks ;;
      org-detection) render_check org-detection detection_render_check.py organisation ;;
      org-guardrails) render_check org-guardrails scp_render_check.py ;;
      audit-batcher) render_check audit-batcher audit_batcher_render_check.py ;;
      database-setup) render_check database-setup database_setup_render_check.py ;;
      parser) render_check parser parser_render_check.py ;;
    esac
}

# Three at a time (up to 8 GB): each module has its own working files, but one can need over two gigabytes. All
# nine modules at once took 12 GB, and the CI runner was lost (PR #77).
failed=0
check_together() { # modules
  local module pid pids="" result
  for module in "$@"; do
    check_module "$module" >"$work/$module.check.log" 2>&1 &
    pids="$pids $!"
  done
  for module in "$@"; do
    pid="${pids# }"; pid="${pid%% *}"; pids="${pids# }"; pids="${pids#"$pid"}"
    result=0
    wait "$pid" || result=$?
    echo "iac-check: $module"
    cat "$work/$module.check.log"
    if [ "$result" -ne 0 ]; then echo "iac-check: $module FAILED"; failed=1; fi
  done
}
# shellcheck disable=SC2086 # module names hold no spaces
set -- $modules
while [ $# -gt 3 ]; do
  check_together "$1" "$2" "$3"
  shift 3
done
if [ $# -gt 0 ]; then check_together "$@"; fi
exit "$failed"
