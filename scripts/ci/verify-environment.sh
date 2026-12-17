#!/usr/bin/env bash
# Verify the GitHub runner toolchain matches what the offline and Android tests
# require, including keytool curve support and pinned Python dependencies.
set -euo pipefail

fail() {
  printf 'verify-environment.sh: %s\n' "$*" >&2
  exit 1
}

if [ "${PYTHONDONTWRITEBYTECODE:-}" != "1" ]; then
  fail "PYTHONDONTWRITEBYTECODE=1 is required to keep __pycache__ out of the work tree"
fi

[ -n "${JAVA_HOME:-}" ] || fail "JAVA_HOME is not set"
for tool in java javac jlink keytool; do
  [ -x "$JAVA_HOME/bin/$tool" ] || fail "full JDK tool missing: $JAVA_HOME/bin/$tool"
done

java_version="$("$JAVA_HOME/bin/java" -version 2>&1 | awk -F'"' '/version "/ { print $2; exit }')"
case "$java_version" in
  21|21.*) ;;
  *) fail "JDK 21 required, found: ${java_version:-unknown}" ;;
esac

keytool_help="$("$JAVA_HOME/bin/keytool" -help 2>&1 || true)"
case "$keytool_help" in
  *-groupname*) ;;
  *) fail "keytool does not support -groupname (needed by SyntheticPki pairing tests)" ;;
esac

command -v python3 >/dev/null 2>&1 || fail "python3 not found on PATH"
PYTHONDONTWRITEBYTECODE=1 python3 - <<'PY'
import importlib.metadata as metadata
import sys

if sys.version_info < (3, 11):
    raise SystemExit(f"Python 3.11+ required, found {sys.version.split()[0]}")
expected = {
    "aiohttp": "3.14.1",
    "cryptography": "48.0.0",
    "jsonschema": "4.26.0",
}
for name, version in expected.items():
    actual = metadata.version(name)
    if actual != version:
        raise SystemExit(f"{name}=={version} required, found {actual}")
import aiohttp  # noqa: F401
import cryptography  # noqa: F401
import jsonschema  # noqa: F401

print(f"Python {sys.version.split()[0]} at {sys.executable}: pinned deps OK")
PY

command -v node >/dev/null 2>&1 || fail "node not found on PATH"
node -e '
const major = Number(process.versions.node.split(".")[0]);
if (major !== 24) {
  console.error(`Node 24 required, found ${process.versions.node}`);
  process.exit(1);
}
console.log(`Node ${process.versions.node}: compatible`);
'

printf 'JDK: %s (%s)\n' "$JAVA_HOME" "$java_version"
printf 'keytool: %s (supports -groupname)\n' "$JAVA_HOME/bin/keytool"
