#!/usr/bin/env bash
# Fail before Gradle resolves the Git revision if offline checks generated
# untracked or bytecode artifacts in the repository.
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_dir="$(cd -- "$script_dir/../.." && pwd -P)"
cd "$repo_dir"

pycache_dirs="$(find . -path './.git' -prune -o -type d -name '__pycache__' -print)"
if [ -n "$pycache_dirs" ]; then
  echo "assert-clean-tree.sh: generated __pycache__ directories in work tree:" >&2
  printf '%s\n' "$pycache_dirs" >&2
  exit 1
fi

pyc_files="$(find . -path './.git' -prune -o -type f \( -name '*.pyc' -o -name '*.pyo' \) -print)"
if [ -n "$pyc_files" ]; then
  echo "assert-clean-tree.sh: generated Python bytecode files in work tree:" >&2
  printf '%s\n' "$pyc_files" >&2
  exit 1
fi

status="$(git status --porcelain=v1 --untracked-files=normal --ignore-submodules=none)"
if [ -n "$status" ]; then
  echo "assert-clean-tree.sh: work tree is not clean after offline checks:" >&2
  printf '%s\n' "$status" >&2
  exit 1
fi
