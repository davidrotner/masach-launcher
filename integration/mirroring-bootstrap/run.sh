#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PYTHONDONTWRITEBYTECODE=1
export JAVA_HOME="${JAVA_HOME:-/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-/home/david/Android/Sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-/home/david/Android/Sdk}"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:--XX:ActiveProcessorCount=2}"
exec nice -n 5 python3 integration/mirroring-bootstrap/test_mirroring_bootstrap.py "$@"
