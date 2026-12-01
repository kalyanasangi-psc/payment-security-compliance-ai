#!/usr/bin/env bash
# Claude Code PostToolUse hook for Edit/Write. Reads the hook JSON on stdin.
# Renders Mermaid when an architecture document changes and validates a compliance pack when one of
# its files changes; exit 2 reports a failure back to Claude.
set -uo pipefail
export PATH="/opt/homebrew/bin:$PATH"
root="$(cd "$(dirname "$0")/../.." && pwd)"
file=$(python3 -I -c 'import json,sys; d=json.load(sys.stdin); print(d.get("tool_input",{}).get("file_path",""))' 2>/dev/null || true)
case "$file" in
  */documentation/architecture/*.md)
    if grep -q '```mermaid' "$file" 2>/dev/null; then
      if ! out=$(cd "$root/tools/docs" && node check-mermaid.mjs "$file" 2>&1); then
        echo "Mermaid render failed after editing $file:" >&2
        echo "$out" >&2
        exit 2
      fi
    fi
    ;;
  */compliance-packs/*/*.json)
    pack_dir="$root/compliance-packs/$(printf '%s' "${file#*/compliance-packs/}" | cut -d/ -f1)"
    cli="$root/compliance-pack-sdk/build/install/psc-pack/bin/psc-pack"
    if [ -x "$cli" ] && [ -f "$pack_dir/manifest.json" ]; then
      if ! out=$("$cli" validate "$pack_dir" 2>/dev/null); then
        echo "psc-pack validate failed after editing $file:" >&2
        echo "$out" >&2
        exit 2
      fi
    fi
    ;;
esac
exit 0
