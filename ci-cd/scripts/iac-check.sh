#!/bin/bash
# Format, validation and mocked tests of the infrastructure code (ADR-0014, D-22): make iac-check.
#
# Runs OpenTofu with an empty environment: no AWS credentials, profile, shared config or metadata
# service, so nothing here can act on an AWS account. The only network access is `init`, which
# downloads the pinned provider and checks it against the module's committed lock file. Working files
# go under build/tofu; no state is kept, because every backend is disabled and the tests mock the provider.
# The last step evaluates the key module in `tofu console`, with the real provider plugin but no
# credentials, and with an empty temporary state.
set -euo pipefail

cd "$(dirname "$0")/../.."
tofu_bin="${1:-tofu}"
work="$PWD/build/tofu"
mkdir -p "$work/home" "$work/plugins"

run_tofu() { # directory, working-file name, then OpenTofu arguments
  local dir="$1" name="$2"
  shift 2
  (
    cd "$dir"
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

for path in infrastructure/modules/*/; do
  module="$(basename "$path")"
  echo "iac-check: $module"
  # One retry: the provider registry is a network dependency.
  init_module "$module" || { sleep 10; init_module "$module"; } || { cat "$work/$module.init.log"; exit 1; }
  run_tofu "$path" "$module" validate -no-color
  run_tofu "$path" "$module" test -no-color
done

# The key policies as the module renders them, against the reviewed templates and the key rules.
root="$PWD"
( cd infrastructure/modules/kms
  env -i PATH="$PATH" HOME="$work/home" AWS_EC2_METADATA_DISABLED=true AWS_CONFIG_FILE=/dev/null \
    AWS_SHARED_CREDENTIALS_FILE=/dev/null TF_DATA_DIR="$work/kms" \
    python3 -I "$root/ci-cd/scripts/kms_render_check.py" "$tofu_bin" console -no-color )
