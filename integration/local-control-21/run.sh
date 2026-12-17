#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
PYTHONDONTWRITEBYTECODE=1 exec nice -n 5 python3 integration/local-control-21/test_local_control_21.py "$@"
