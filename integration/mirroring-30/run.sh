#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PYTHONDONTWRITEBYTECODE=1
python3 integration/mirroring-30/test_mirroring_30.py "$@"
python3 integration/mirroring-30/test_mirroring_trial_registration.py "$@"
