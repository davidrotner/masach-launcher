#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
PYTHONDONTWRITEBYTECODE=1 exec nice -n 5 python3 integration/video-22/test_video_22.py "$@"
