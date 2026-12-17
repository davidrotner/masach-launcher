#!/usr/bin/env bash
# Read-only Masach release candidate validation. Never signs, builds or publishes.
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
if ! command -v python3 >/dev/null 2>&1; then
  printf 'release-check.sh: python3 is required\n' >&2
  exit 1
fi
exec python3 "$script_dir/release-check.py" "$@"
