#!/usr/bin/env bash
# Fixture tests for scripts/release-check.sh. Creates disposable repos under
# TMPDIR, never touches the working tree or any signing key, and expects every
# invalid case to fail closed.
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_root="$(cd -- "$script_dir/.." && pwd -P)"
checker="$script_dir/release-check.sh"

sdk_dir="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk_dir" ] && [ -d "${HOME:-}/Android/Sdk" ]; then
  sdk_dir="${HOME}/Android/Sdk"
fi
if [ -z "$sdk_dir" ] || [ ! -x "$sdk_dir/build-tools/34.0.0/aapt2" ] || [ ! -x "$sdk_dir/build-tools/34.0.0/apksigner" ] || [ ! -f "$sdk_dir/platforms/android-34/android.jar" ]; then
  printf 'release-check-test.sh: Android SDK 34 build-tools/platform not found\n' >&2
  exit 1
fi
export ANDROID_HOME="$sdk_dir"
export ANDROID_SDK_ROOT="$sdk_dir"
if ! command -v openssl >/dev/null 2>&1; then
  printf 'release-check-test.sh: openssl is required for ephemeral anchor fixtures\n' >&2
  exit 1
fi

tmp_root="$(mktemp -d "${TMPDIR:-/tmp}/masach-release-check-test.XXXXXX")"
trap 'rm -rf "$tmp_root"' EXIT
passed=0

make_fixture() {
  local dir="$1"
  mkdir -p "$dir/app/src/main/assets" "$dir/app/src/main/res" "$dir/app/src/release"
  cp "$repo_root/app/build.gradle.kts" "$dir/app/build.gradle.kts"
  cp "$repo_root/app/src/main/AndroidManifest.xml" "$dir/app/src/main/AndroidManifest.xml"
  cp "$repo_root/app/src/release/AndroidManifest.xml" "$dir/app/src/release/AndroidManifest.xml"
  cp -R "$repo_root/app/src/main/assets/licenses" "$dir/app/src/main/assets/licenses"
  cp -R "$repo_root/app/src/main/assets/wallpapers" "$dir/app/src/main/assets/wallpapers"
  cp -R "$repo_root/app/src/main/res/font" "$dir/app/src/main/res/font"
  git -C "$dir" init -q
  git -C "$dir" add -A
  git -C "$dir" -c user.name=Fixture -c user.email=fixture@example.invalid \
    -c commit.gpgsign=false commit -q -m fixture
}

commit_fixture() {
  local dir="$1" message="$2"
  git -C "$dir" add -A
  git -C "$dir" -c user.name=Fixture -c user.email=fixture@example.invalid \
    -c commit.gpgsign=false commit -q -m "$message"
}

run_fail() {
  local name="$1" expected="$2"
  shift 2
  local status output
  if output="$("$checker" "$@" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  if [ "$status" -eq 0 ]; then
    printf 'FAIL fixture (%s): expected non-zero exit\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if ! printf '%s\n' "$output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (%s): output missing %q\n%s\n' "$name" "$expected" "$output" >&2
    exit 1
  fi
  passed=$((passed + 1))
  printf 'PASS fixture: %s\n' "$name"
}

run_fail_without() {
  local name="$1" expected="$2" forbidden="$3"
  shift 3
  local status output
  if output="$("$@" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  if [ "$status" -eq 0 ]; then
    printf 'FAIL fixture (%s): expected non-zero exit\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if ! printf '%s\n' "$output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (%s): output missing %q\n%s\n' "$name" "$expected" "$output" >&2
    exit 1
  fi
  if printf '%s\n' "$output" | grep -Fq -- "$forbidden"; then
    printf 'FAIL fixture (%s): output unexpectedly contained %q\n%s\n' "$name" "$forbidden" "$output" >&2
    exit 1
  fi
  passed=$((passed + 1))
  printf 'PASS fixture: %s\n' "$name"
}

base="$tmp_root/base"
make_fixture "$base"
valid_unsigned="$tmp_root/valid-unsigned.apk"

python3 - "$tmp_root/invalid.apk" <<'PY'
import sys
import zipfile
with zipfile.ZipFile(sys.argv[1], "w") as archive:
    archive.writestr("AndroidManifest.xml", b"not-a-binary-android-manifest")
PY

# A structurally valid unsigned APK: apksigner must fail specifically with
# DOES NOT VERIFY / Missing META-INF/MANIFEST.MF, not crash on the manifest.
cat > "$tmp_root/minimal-manifest.xml" <<'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="io.github.davidrotner.masach"
    android:versionCode="2"
    android:versionName="1.1.0">
    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
    <application android:label="masach" />
</manifest>
EOF
"$sdk_dir/build-tools/34.0.0/aapt2" link \
  -o "$valid_unsigned" \
  -I "$sdk_dir/platforms/android-34/android.jar" \
  --manifest "$tmp_root/minimal-manifest.xml"

run_fail "missing APK" "APK not found" --repo "$base" "$tmp_root/does-not-exist.apk"
run_fail "malformed manifest/apksigner tool failure" "apksigner tool failure" --repo "$base" "$tmp_root/invalid.apk"
run_fail "valid unsigned APK rejected as candidate" "APK signature verification failed" --repo "$base" "$valid_unsigned"
run_fail "unsigned APK missing license" "APK missing required license/notice" --repo "$base" "$valid_unsigned"
run_fail "missing packaged build metadata rejected" "APK missing required packaged build metadata" --repo "$base" "$valid_unsigned"

dirty="$tmp_root/dirty"
cp -a "$base" "$dirty"
touch "$dirty/untracked-fixture.txt"
run_fail "dirty working tree" "repository tree is not clean" --repo "$dirty" "$valid_unsigned"

nonmono="$tmp_root/nonmono"
cp -a "$base" "$nonmono"
python3 - "$nonmono/app/build.gradle.kts" <<'PY'
import re
import sys
from pathlib import Path
path = Path(sys.argv[1])
text = path.read_text(encoding="utf-8")
text = re.sub(r'^val appVersionName = "[^"]+"\s*$', 'val appVersionName = "1.0"', text, flags=re.MULTILINE)
text = re.sub(r'^val appVersionCode = \d+\s*$', 'val appVersionCode = 1', text, flags=re.MULTILINE)
path.write_text(text, encoding="utf-8")
PY
commit_fixture "$nonmono" "fixture baseline version"
run_fail "non-monotonic source version" "must be greater than baseline" --repo "$nonmono" "$valid_unsigned"

tampered_license="$tmp_root/tampered-license"
cp -a "$base" "$tampered_license"
printf '\ntampered fixture\n' >> "$tampered_license/app/src/main/assets/licenses/OFL-1.1.txt"
commit_fixture "$tampered_license" "fixture bad license"
run_fail "tampered license source" "license/notice source mismatch" --repo "$tampered_license" "$valid_unsigned"

missing_font="$tmp_root/missing-font"
cp -a "$base" "$missing_font"
rm "$missing_font/app/src/main/res/font/noto_sans_light.ttf"
commit_fixture "$missing_font" "fixture missing font"
run_fail "missing font source" "font source missing" --repo "$missing_font" "$valid_unsigned"

missing_wallpaper="$tmp_root/missing-wallpaper"
cp -a "$base" "$missing_wallpaper"
rm "$missing_wallpaper/app/src/main/assets/wallpapers/w5_jellyfish_thumb.jpg"
commit_fixture "$missing_wallpaper" "fixture missing wallpaper"
run_fail "missing wallpaper source" "wallpaper source missing" --repo "$missing_wallpaper" "$valid_unsigned"

nogit="$tmp_root/nogit"
mkdir -p "$nogit"
cp -a "$base/app" "$nogit/app"
run_fail "not a git work tree" "not a readable git work tree" --repo "$nogit" "$valid_unsigned"

no_sdk="$tmp_root/no-sdk"
mkdir -p "$no_sdk"
if output="$(env -u ANDROID_HOME -u ANDROID_SDK_ROOT PATH=/usr/bin:/bin \
    "$checker" --repo "$base" "$valid_unsigned" 2>&1)"; then
  status=0
else
  status=$?
fi
if [ "$status" -eq 0 ] || ! printf '%s\n' "$output" | grep -Fq -- "Android SDK tool not found: aapt2"; then
  printf 'FAIL fixture (missing SDK tools): expected fail-closed tool error\n%s\n' "$output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: missing SDK tools\n'

ignored="$tmp_root/ignored-config"
cp -a "$base" "$ignored"
printf 'storePassword=SECRET_SENTINEL_DO_NOT_READ\n' > "$ignored/keystore.properties"
printf 'sdk.dir=/tmp/SECRET_SENTINEL_LOCAL\n' > "$ignored/local.properties"
run_fail_without "CI ignored local config fails without reading secrets" \
  "ignored local configuration must be absent from the CI release-check repository" "SECRET_SENTINEL" \
  "$checker" --ci-unsigned --repo "$ignored" "$valid_unsigned"

# Signed-candidate mode tolerates ignored personal config (presence only,
# never read) so safe local validation does not require moving personal files.
if ignored_signed_output="$("$checker" --repo "$ignored" "$valid_unsigned" 2>&1)"; then
  printf 'FAIL fixture (signed candidate tolerates ignored config): expected signature failure\n%s\n' "$ignored_signed_output" >&2
  exit 1
fi
if printf '%s\n' "$ignored_signed_output" | grep -Fq -- "ignored local configuration must be absent"; then
  printf 'FAIL fixture (signed candidate tolerates ignored config): config presence blocked validation\n%s\n' "$ignored_signed_output" >&2
  exit 1
fi
if printf '%s\n' "$ignored_signed_output" | grep -Fq -- "SECRET_SENTINEL"; then
  printf 'FAIL fixture (signed candidate tolerates ignored config): sentinel leaked\n%s\n' "$ignored_signed_output" >&2
  exit 1
fi
if ! printf '%s\n' "$ignored_signed_output" | grep -Fq -- "APK signature verification failed"; then
  printf 'FAIL fixture (signed candidate tolerates ignored config): missing signature failure\n%s\n' "$ignored_signed_output" >&2
  exit 1
fi
if ! printf '%s\n' "$ignored_signed_output" | grep -Fq -- "ignored local configuration present for local build; contents not read or used"; then
  printf 'FAIL fixture (signed candidate tolerates ignored config): missing unread note\n%s\n' "$ignored_signed_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: signed candidate tolerates ignored config without reading secrets\n'

fake_sdk="$tmp_root/fake-sdk-crash"
mkdir -p "$fake_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$fake_sdk/build-tools/34.0.0/aapt2"
cat > "$fake_sdk/build-tools/34.0.0/apksigner" <<'EOF'
#!/usr/bin/env bash
exit 139
EOF
chmod +x "$fake_sdk/build-tools/34.0.0/apksigner"
run_fail_without "crashing apksigner is a tool error, not unsigned proof" \
  "apksigner tool failure" "unsigned or tampered" \
  env ANDROID_HOME="$fake_sdk" ANDROID_SDK_ROOT="$fake_sdk" PATH=/usr/bin:/bin \
    "$checker" --repo "$base" "$valid_unsigned"

ambiguous_sdk="$tmp_root/fake-sdk-ambiguous"
mkdir -p "$ambiguous_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$ambiguous_sdk/build-tools/34.0.0/aapt2"
cat > "$ambiguous_sdk/build-tools/34.0.0/apksigner" <<'EOF'
#!/usr/bin/env bash
printf 'DOES NOT VERIFY\n'
exit 1
EOF
chmod +x "$ambiguous_sdk/build-tools/34.0.0/apksigner"
run_fail_without "ambiguous apksigner output fails closed" \
  "ambiguous apksigner output" "release-check: PASS" \
  env ANDROID_HOME="$ambiguous_sdk" ANDROID_SDK_ROOT="$ambiguous_sdk" PATH=/usr/bin:/bin \
    "$checker" --repo "$base" "$valid_unsigned"

missing_sig_sdk="$tmp_root/fake-sdk-missing-apksigner"
mkdir -p "$missing_sig_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$missing_sig_sdk/build-tools/34.0.0/aapt2"
run_fail_without "missing apksigner fails closed" \
  "Android SDK tool not found: apksigner" "release-check: PASS" \
  env ANDROID_HOME="$missing_sig_sdk" ANDROID_SDK_ROOT="$missing_sig_sdk" PATH=/usr/bin:/bin \
    "$checker" --repo "$base" "$valid_unsigned"

# --- Update metadata trust anchor fixtures (ephemeral public test keys only) ---
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 \
  -out "$tmp_root/anchor-key1.pem" >/dev/null 2>&1
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 \
  -out "$tmp_root/anchor-key2.pem" >/dev/null 2>&1
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:1024 \
  -out "$tmp_root/anchor-weak.pem" >/dev/null 2>&1
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 \
  -out "$tmp_root/anchor-ec.pem" >/dev/null 2>&1
for name in key1 key2 weak ec; do
  openssl pkey -in "$tmp_root/anchor-$name.pem" -pubout -outform DER \
    -out "$tmp_root/anchor-$name.der" >/dev/null 2>&1
done
python3 - "$tmp_root" <<'PY'
import base64
import sys
from pathlib import Path

root = Path(sys.argv[1])
der1 = (root / "anchor-key1.der").read_bytes()
der2 = (root / "anchor-key2.der").read_bytes()
weak = (root / "anchor-weak.der").read_bytes()
ec = (root / "anchor-ec.der").read_bytes()

def cfg(der: bytes, key_id: str = "tv-update-test-1", rstrip: bool = False) -> bytes:
    encoded = base64.b64encode(der).decode("ascii")
    if rstrip:
        encoded = encoded.rstrip("=")
    return f"keyId={key_id}\nspkiDerBase64={encoded}\n".encode("ascii")

def nonminimal_outer_length(der: bytes) -> bytes:
    assert der[0] == 0x30
    first = der[1]
    if first < 0x80:
        content = der[2:]
        return bytes([0x30, 0x81, len(content)]) + content
    count = first & 0x7F
    content = der[2 + count :]
    length_bytes = b"\x00" + len(content).to_bytes(count, "big")
    return bytes([0x30, 0x80 | (count + 1)]) + length_bytes + content

valid = cfg(der1)
(root / "anchor-valid1.txt").write_bytes(valid)
(root / "anchor-valid1-crlf.txt").write_bytes(
    f"spkiDerBase64={base64.b64encode(der1).decode('ascii').rstrip('=')}\r\n"
    f"keyId=tv-update-test-1\r\n".encode("ascii")
)
(root / "anchor-valid2.txt").write_bytes(cfg(der2))
(root / "anchor-weak.txt").write_bytes(cfg(weak))
(root / "anchor-bad-keyid.txt").write_bytes(cfg(der1, key_id="BAD"))
(root / "anchor-noncanonical.txt").write_bytes(cfg(der1 + b"\x00"))
(root / "anchor-nonminimal-der.txt").write_bytes(
    cfg(nonminimal_outer_length(der1))
)
(root / "anchor-non-rsa.txt").write_bytes(cfg(ec))
(root / "anchor-extra-line.txt").write_bytes(valid + b"extra=1\n")
(root / "anchor-two-trailing-newlines.txt").write_bytes(valid + b"\n")
(root / "anchor-duplicate.txt").write_bytes(
    b"keyId=tv-update-test-1\nkeyId=tv-update-test-1\n"
)
(root / "anchor-unknown-field.txt").write_bytes(
    f"unknown=1\nspkiDerBase64={base64.b64encode(der1).decode('ascii')}\n".encode("ascii")
)
(root / "anchor-missing-field.txt").write_bytes(b"keyId=tv-update-test-1\n")
(root / "anchor-whitespace.txt").write_bytes(
    cfg(der1).replace(b"\n", b" \n", 1)
)
(root / "anchor-base64.txt").write_bytes(
    b"keyId=tv-update-test-1\nspkiDerBase64=!!!!\n"
)
(root / "anchor-nonascii.txt").write_bytes(
    b"keyId=tv-update-test-1\nspkiDerBase64=\xc3\xa9\n"
)
(root / "anchor-empty.txt").write_bytes(b"")
(root / "anchor-oversized.txt").write_bytes(b"x" * (8 * 1024 + 1))
PY

make_anchor_apk() {
  local apk="$1" output="$2" anchor_file="$3"
  python3 - "$apk" "$output" "$anchor_file" <<'PY'
import sys
import zipfile

source, output, anchor_file = sys.argv[1:4]
anchor = open(anchor_file, "rb").read()
with zipfile.ZipFile(source) as src, zipfile.ZipFile(output, "w") as dst:
    for info in src.infolist():
        dst.writestr(info, src.read(info.filename))
    dst.writestr("assets/update/metadata-trust-anchor.txt", anchor)
PY
}
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-anchor1.apk" "$tmp_root/anchor-valid1.txt"
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-anchor-crlf.apk" "$tmp_root/anchor-valid1-crlf.txt"
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-anchor2.apk" "$tmp_root/anchor-valid2.txt"
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-weak.apk" "$tmp_root/anchor-weak.txt"
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-noncanonical.apk" "$tmp_root/anchor-noncanonical.txt"

run_fail "required update anchor absent fails closed" \
  "update trust anchor required (--require-update-anchor) but absent" \
  --require-update-anchor --repo "$base" "$valid_unsigned"

anchor_src_only="$tmp_root/anchor-source-only"
cp -a "$base" "$anchor_src_only"
mkdir -p "$anchor_src_only/app/src/main/assets/update"
cp "$tmp_root/anchor-valid1.txt" \
  "$anchor_src_only/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_src_only" "fixture source-only update anchor"
run_fail "one-sided update anchor in source rejected" \
  "update trust anchor is one-sided: present in source but missing from APK" \
  --repo "$anchor_src_only" "$valid_unsigned"

run_fail "one-sided update anchor in APK rejected" \
  "update trust anchor is one-sided: present in APK but missing from source" \
  --repo "$base" "$tmp_root/unsigned-anchor1.apk"

anchor_crlf="$tmp_root/anchor-crlf"
cp -a "$base" "$anchor_crlf"
mkdir -p "$anchor_crlf/app/src/main/assets/update"
cp "$tmp_root/anchor-valid1-crlf.txt" \
  "$anchor_crlf/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_crlf" "fixture CRLF reversed unpadded update anchor"
anchor_crlf_output="$("$checker" --repo "$anchor_crlf" \
  "$tmp_root/unsigned-anchor-crlf.apk" 2>&1 || true)"
if ! printf '%s\n' "$anchor_crlf_output" | grep -Fq -- \
  "OK update trust anchor valid and identical in source and APK (keyId=tv-update-test-1, RSA 2048 bits); updates enabled"; then
  printf 'FAIL fixture (CRLF/reversed/unpadded update anchor accepted): note missing\n%s\n' \
    "$anchor_crlf_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: runtime-accepted CRLF/reversed/unpadded valid update anchor accepted\n'

anchor_mismatch="$tmp_root/anchor-mismatch"
cp -a "$anchor_src_only" "$anchor_mismatch"
run_fail "update anchor source/APK mismatch rejected" \
  "update trust anchor source and APK bytes differ" \
  --repo "$anchor_mismatch" "$tmp_root/unsigned-anchor2.apk"

anchor_weak="$tmp_root/anchor-weak"
cp -a "$base" "$anchor_weak"
mkdir -p "$anchor_weak/app/src/main/assets/update"
cp "$tmp_root/anchor-weak.txt" \
  "$anchor_weak/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_weak" "fixture weak update anchor"
run_fail "weak RSA update anchor rejected" \
  "RSA public key must be 2048..8192 bits" \
  --repo "$anchor_weak" "$tmp_root/unsigned-weak.apk"

anchor_noncanonical="$tmp_root/anchor-noncanonical"
cp -a "$base" "$anchor_noncanonical"
mkdir -p "$anchor_noncanonical/app/src/main/assets/update"
cp "$tmp_root/anchor-noncanonical.txt" \
  "$anchor_noncanonical/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_noncanonical" "fixture noncanonical DER update anchor"
run_fail "non-canonical SPKI DER update anchor rejected" \
  "SPKI DER must be exactly one SEQUENCE" \
  --repo "$anchor_noncanonical" "$tmp_root/unsigned-noncanonical.apk"

anchor_bad_keyid="$tmp_root/anchor-bad-keyid"
cp -a "$base" "$anchor_bad_keyid"
mkdir -p "$anchor_bad_keyid/app/src/main/assets/update"
cp "$tmp_root/anchor-bad-keyid.txt" \
  "$anchor_bad_keyid/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_bad_keyid" "fixture invalid keyId update anchor"
make_anchor_apk "$valid_unsigned" "$tmp_root/unsigned-bad-keyid.apk" "$tmp_root/anchor-bad-keyid.txt"
run_fail "invalid update anchor keyId rejected" \
  "keyId must match" \
  --repo "$anchor_bad_keyid" "$tmp_root/unsigned-bad-keyid.apk"

anchor_extra_source="$tmp_root/anchor-extra-source"
cp -a "$anchor_src_only" "$anchor_extra_source"
printf 'unexpected fixture\n' \
  > "$anchor_extra_source/app/src/main/assets/update/other-fixture.txt"
commit_fixture "$anchor_extra_source" "fixture unexpected source update asset"
run_fail "unexpected source update asset rejected" \
  "unexpected source update asset: assets/update/other-fixture.txt" \
  --repo "$anchor_extra_source" "$tmp_root/unsigned-anchor1.apk"

make_bad_anchor_case() {
  local name="$1" file="$2" expected="$3"
  local dir="$tmp_root/anchor-bad-$name"
  cp -a "$base" "$dir"
  mkdir -p "$dir/app/src/main/assets/update"
  cp "$tmp_root/$file" \
    "$dir/app/src/main/assets/update/metadata-trust-anchor.txt"
  commit_fixture "$dir" "fixture bad update anchor $name"
  local apk="$tmp_root/unsigned-bad-$name.apk"
  make_anchor_apk "$valid_unsigned" "$apk" "$tmp_root/$file"
  run_fail "invalid update anchor ($name)" "$expected" --repo "$dir" "$apk"
}

make_bad_anchor_case "extra-line" "anchor-extra-line.txt" \
  "anchor file must contain exactly two key=value lines"
make_bad_anchor_case "two-trailing-newlines" "anchor-two-trailing-newlines.txt" \
  "anchor file must contain exactly two key=value lines"
make_bad_anchor_case "duplicate-field" "anchor-duplicate.txt" \
  "duplicate anchor field: 'keyId'"
make_bad_anchor_case "unknown-field" "anchor-unknown-field.txt" \
  "unknown anchor field: 'unknown'"
make_bad_anchor_case "missing-field" "anchor-missing-field.txt" \
  "anchor file must contain exactly two key=value lines"
make_bad_anchor_case "value-whitespace" "anchor-whitespace.txt" \
  "anchor value must not contain whitespace"
make_bad_anchor_case "invalid-base64" "anchor-base64.txt" \
  "illegal base64 character"
make_bad_anchor_case "non-ascii" "anchor-nonascii.txt" \
  "anchor file must be printable ASCII plus LF/CR only"
make_bad_anchor_case "empty" "anchor-empty.txt" \
  "anchor file is empty"
make_bad_anchor_case "oversized" "anchor-oversized.txt" \
  "anchor file exceeds 8192 bytes"
make_bad_anchor_case "non-rsa" "anchor-non-rsa.txt" \
  "SPKI algorithm must be rsaEncryption"
make_bad_anchor_case "nonminimal-der" "anchor-nonminimal-der.txt" \
  "non-minimal DER length"

# CI clean-tree validation matches Gradle: non-ignored untracked files fail,
# while ignored build/cache paths stay allowed.
ci_untracked="$tmp_root/ci-untracked"
cp -a "$base" "$ci_untracked"
cp .gitignore "$ci_untracked/.gitignore"
commit_fixture "$ci_untracked" "fixture gitignore for CI untracked test"
touch "$ci_untracked/untracked-ci-fixture.txt"
run_fail "CI untracked non-ignored file fails clean-tree validation" \
  "CI repository tree is not clean" \
  --ci-unsigned --repo "$ci_untracked" "$valid_unsigned"

ci_ignored="$tmp_root/ci-ignored"
cp -a "$base" "$ci_ignored"
cp .gitignore "$ci_ignored/.gitignore"
commit_fixture "$ci_ignored" "fixture gitignore for CI ignored test"
mkdir -p "$ci_ignored/build"
printf 'ignored build cache\n' > "$ci_ignored/build/ignored-cache.tmp"
ci_ignored_output="$("$checker" --ci-unsigned --repo "$ci_ignored" "$valid_unsigned" 2>&1 || true)"
if ! printf '%s\n' "$ci_ignored_output" | grep -Fq -- "OK repository tree clean at"; then
  printf 'FAIL fixture (CI ignored build path allowed): clean-tree note missing\n%s\n' "$ci_ignored_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: CI ignores gitignored build paths like Gradle\n'

printf 'release-check-test.sh: %d fixture failure cases passed\n' "$passed"
