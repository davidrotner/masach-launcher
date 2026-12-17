#!/usr/bin/env bash
# Build Masach with a full JDK 17/21 without changing global settings.
# Usage: scripts/build-local.sh [Gradle arguments...]
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_dir="$(cd -- "$script_dir/.." && pwd -P)"
gradlew="$repo_dir/gradlew"

usage() {
  cat <<'EOF'
Usage: scripts/build-local.sh [Gradle arguments...]

Runs the project Gradle wrapper with a full JDK 17 or 21 (java, javac, jlink).
Checks explicit JAVA_HOME first, then Android Studio's bundled JBR and
installed full JDKs. Does not modify global environment or Gradle files.

Examples:
  scripts/build-local.sh :app:assembleDebug --max-workers=1
  scripts/build-local.sh :app:testDebugUnitTest --max-workers=1
  scripts/build-local.sh --version
  JAVA_HOME=/path/to/full-jdk-21 scripts/build-local.sh :app:assembleDebug
EOF
}

fail() {
  printf 'build-local.sh: %s\n' "$*" >&2
  exit 1
}

if [ "$#" -eq 0 ]; then
  usage >&2
  exit 2
fi

[ -f "$gradlew" ] || fail "Gradle wrapper not found: $gradlew"
[ -x "$gradlew" ] || fail "Gradle wrapper is not executable: $gradlew"

is_full_jdk_dir() {
  local dir="$1"
  [ -d "$dir" ] && [ -x "$dir/bin/java" ] && [ -x "$dir/bin/javac" ] && [ -x "$dir/bin/jlink" ]
}

missing_jdk_tools() {
  local dir="$1" tool missing=()
  for tool in java javac jlink; do
    [ -x "$dir/bin/$tool" ] || missing+=("$tool")
  done
  printf '%s' "${missing[*]}"
}

java_major() {
  local dir="$1" version major
  if ! version="$("$dir/bin/java" -version 2>&1 | awk -F'"' '/version "/ { print $2; exit }')"; then
    return 1
  fi
  [ -n "$version" ] || return 1
  case "$version" in
    1.*) version="${version#1.}" ;;
  esac
  major="${version%%[!0-9]*}"
  case "$major" in
    17|21) printf '%s\n' "$major" ;;
    *) return 1 ;;
  esac
}

resolve_dir() {
  local dir="$1"
  (cd -- "$dir" && pwd -P)
}

select_explicit_java_home() {
  local raw="$1" dir missing major first_line
  [ -d "$raw" ] || fail "JAVA_HOME does not exist or is not a directory: $raw"
  dir="$(resolve_dir "$raw")" || fail "Cannot resolve JAVA_HOME: $raw"

  if ! is_full_jdk_dir "$dir"; then
    missing="$(missing_jdk_tools "$dir")"
    fail "JAVA_HOME=$raw is not a full JDK (missing: ${missing:-java}). A full JDK 17 or 21 with java, javac and jlink is required; the host default java may be JRE-only."
  fi

  if ! major="$(java_major "$dir")"; then
    first_line="$("$dir/bin/java" -version 2>&1 | head -n 1 || true)"
    fail "JAVA_HOME=$raw is not a supported full JDK (found: ${first_line:-unknown}). Use JDK 17 or 21."
  fi
  printf '%s\n' "$dir"
}

find_auto_java_home() {
  local candidates=() dir home_dir="${HOME:-}" javac_bin javac_real selected
  local -a globbed

  add_candidate() {
    local candidate="$1"
    [ -n "$candidate" ] && [ -d "$candidate" ] || return 0
    candidates+=("$candidate")
  }

  # Android Studio bundled JBR (common locations; not a complete search).
  if [ -n "${ANDROID_STUDIO_HOME:-}" ]; then
    add_candidate "$ANDROID_STUDIO_HOME/jbr"
    add_candidate "$ANDROID_STUDIO_HOME"
  fi
  if [ -n "$home_dir" ]; then
    add_candidate "$home_dir/android-studio/jbr"
    add_candidate "$home_dir/Android/android-studio/jbr"
    add_candidate "$home_dir/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  fi
  add_candidate "/opt/android-studio/jbr"
  add_candidate "/usr/local/android-studio/jbr"
  add_candidate "/snap/android-studio/current/android-studio/jbr"
  add_candidate "/snap/android-studio/current/jbr"
  add_candidate "/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  add_candidate "/var/lib/flatpak/app/com.google.AndroidStudio/current/active/files/extra/android-studio/jbr"
  if [ -n "$home_dir" ]; then
    add_candidate "$home_dir/.local/share/flatpak/app/com.google.AndroidStudio/current/active/files/extra/android-studio/jbr"
  fi

  shopt -s nullglob
  globbed=()
  if [ -n "$home_dir" ]; then
    globbed+=("$home_dir/.local/share/JetBrains/Toolbox/apps/AndroidStudio"/*/jbr)
    globbed+=("$home_dir/.local/share/JetBrains/Toolbox/apps/AndroidStudio"/*/*/jbr)
  fi
  shopt -u nullglob
  for dir in "${globbed[@]}"; do
    add_candidate "$dir"
  done

  # A full JDK already on PATH (resolve javac symlink when possible).
  if command -v javac >/dev/null 2>&1; then
    javac_bin="$(command -v javac)"
    if javac_real="$(readlink -f -- "$javac_bin" 2>/dev/null)" && [ -n "$javac_real" ]; then
      add_candidate "$(dirname -- "$(dirname -- "$javac_real")")"
    fi
  fi

  # Installed full JDKs.
  shopt -s nullglob
  globbed=(/usr/lib/jvm/* /usr/local/openjdk-* /opt/java/* /opt/jdk*)
  shopt -u nullglob
  for dir in "${globbed[@]}"; do
    add_candidate "$dir"
  done
  if [ -n "$home_dir" ]; then
    shopt -s nullglob
    globbed=("$home_dir/.jdks"/* "$home_dir/.gradle/jdks"/* "$home_dir/.sdkman/candidates/java"/*)
    shopt -u nullglob
    for dir in "${globbed[@]}"; do
      add_candidate "$dir"
    done
  fi
  shopt -s nullglob
  globbed=(/Library/Java/JavaVirtualMachines/*/Contents/Home)
  shopt -u nullglob
  for dir in "${globbed[@]}"; do
    add_candidate "$dir"
  done

  selected=""
  for dir in "${candidates[@]}"; do
    if is_full_jdk_dir "$dir" && java_major "$dir" >/dev/null; then
      selected="$(resolve_dir "$dir")"
      break
    fi
  done

  [ -n "$selected" ] || fail "No full JDK 17 or 21 found with java, javac and jlink. Install a full JDK 17/21 or set JAVA_HOME to one (for example, a temporary extracted JDK). Android Studio's bundled JBR also works."
  printf '%s\n' "$selected"
}

if [ -n "${JAVA_HOME:-}" ]; then
  jdk_home="$(select_explicit_java_home "$JAVA_HOME")"
else
  jdk_home="$(find_auto_java_home)"
fi

export JAVA_HOME="$jdk_home"
export PATH="$jdk_home/bin:$PATH"
exec "$gradlew" "$@"
