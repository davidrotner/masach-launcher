#!/usr/bin/env bash
# Create an isolated CI virtual environment outside the repository with pinned
# Python dependencies. Exposes its bin directory to subsequent GitHub Actions
# steps through GITHUB_PATH so literal `python3` subprocesses used by the hub
# and LocalHub/RenewalHubE2eTest resolve to the pinned environment.
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_dir="$(cd -- "$script_dir/../.." && pwd -P)"
venv_dir="${MASACH_CI_VENV:-${RUNNER_TEMP:-/tmp}/masach-ci-venv}"
python_bin="${PYTHON:-python3}"

case "$venv_dir" in
  "$repo_dir"|"$repo_dir"/*)
    echo "setup-python.sh: CI venv must be outside the repository: $venv_dir" >&2
    exit 1
    ;;
esac

"$python_bin" - <<'PY'
import sys

if sys.version_info < (3, 11):
    raise SystemExit(f"Python 3.11+ required, found {sys.version.split()[0]}")
PY

rm -rf -- "$venv_dir"
"$python_bin" -m venv "$venv_dir"
"$venv_dir/bin/python" -m pip install \
  --disable-pip-version-check \
  --no-cache-dir \
  -r "$repo_dir/scripts/ci/requirements.txt"

if [ ! -x "$venv_dir/bin/python3" ]; then
  ln -s python "$venv_dir/bin/python3"
fi

if [ -n "${GITHUB_PATH:-}" ]; then
  printf '%s\n' "$venv_dir/bin" >> "$GITHUB_PATH"
fi

"$venv_dir/bin/python" -c 'import aiohttp, cryptography, jsonschema; print("CI Python environment ready")'
