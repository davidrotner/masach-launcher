#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export PYTHONDONTWRITEBYTECODE=1

# Hard upper bound independent of the Python lifetime timer.  The Python helper
# enforces the configured lifetime (60..3600s) exactly and cleans up in a
# finally block; this wrapper remains a final safety net.
if command -v timeout >/dev/null 2>&1; then
  exec timeout --signal=TERM --kill-after=10s 3620s \
    python3 "$SCRIPT_DIR/tailnet_trial.py" start "$@"
fi
exec python3 "$SCRIPT_DIR/tailnet_trial.py" start "$@"
