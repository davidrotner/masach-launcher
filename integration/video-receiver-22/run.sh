#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export JAVA_HOME="${JAVA_HOME:-/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-/home/david/Android/Sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:--XX:ActiveProcessorCount=2}"
export PATH="$JAVA_HOME/bin:$PATH"
exec nice -n 5 flock /tmp/masach-night-gradle.lock \
  env PYTHONDONTWRITEBYTECODE=1 python3 integration/video-receiver-22/test_video_receiver_22.py "$@"
