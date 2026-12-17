#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PYTHONDONTWRITEBYTECODE=1
exec nice -n 5 python3 integration/tailnet-30/test_tailnet_30.py "$@"
