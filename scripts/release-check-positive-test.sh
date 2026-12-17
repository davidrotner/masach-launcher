#!/usr/bin/env bash
# Positive end-to-end and isolated negative fixture tests for scripts/release-check.sh.
#
# Creates only disposable fixtures under TMPDIR. It signs a copy of an existing
# unsigned 1.1 release APK with an ephemeral test-only key, and substitutes the
# test certificate pin only inside a temporary copy of the checker. It never
# edits the production checker or pin, never uses a real signing key, and never
# builds, installs, publishes, accesses the network or modifies the repository.
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_root="$(cd -- "$script_dir/.." && pwd -P)"
production_checker="$script_dir/release-check.sh"
production_py="$script_dir/release-check.py"
unsigned_apk="${1:-${MASACH_UNSIGNED_RELEASE_APK:-/tmp/opencode/masach-r1-fix-20261216/app/build/outputs/apk/release/app-release-unsigned.apk}}"

EXPECTED_PACKAGE="io.github.davidrotner.masach"
EXPECTED_VERSION_NAME="1.1.0"
EXPECTED_VERSION_CODE="2"
EXPECTED_PRODUCTION_PIN="c7b6f8496613cbdfc35cbdfb5cfdef54723dc58c3df2cf7ba772ccf3a41d05d2"

fail() {
  printf 'release-check-positive-test.sh: %s\n' "$*" >&2
  exit 1
}

[ -f "$unsigned_apk" ] && [ -r "$unsigned_apk" ] || fail "unsigned release APK not found: $unsigned_apk"
for tool in python3 git java keytool sha256sum openssl; do
  command -v "$tool" >/dev/null 2>&1 || fail "required tool not found: $tool"
done

sdk_dir="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk_dir" ] && [ -d "${HOME:-}/Android/Sdk" ]; then
  sdk_dir="${HOME}/Android/Sdk"
fi
[ -n "$sdk_dir" ] || fail "Android SDK not found"
aapt2="$sdk_dir/build-tools/34.0.0/aapt2"
apksigner="$sdk_dir/build-tools/34.0.0/apksigner"
[ -x "$aapt2" ] || fail "aapt2 not found under $sdk_dir/build-tools/34.0.0"
[ -x "$apksigner" ] || fail "apksigner not found under $sdk_dir/build-tools/34.0.0"
export ANDROID_HOME="$sdk_dir"
export ANDROID_SDK_ROOT="$sdk_dir"

umask 077
tmp_root="$(mktemp -d "${TMPDIR:-/tmp}/masach-release-check-positive.XXXXXX")"
trap 'rm -rf "$tmp_root"' EXIT

prod_sh_before="$(sha256sum "$production_checker" | awk '{print $1}')"
prod_py_before="$(sha256sum "$production_py" | awk '{print $1}')"
input_apk_before="$(sha256sum "$unsigned_apk" | awk '{print $1}')"

production_pin="$(python3 - "$production_py" <<'PY'
import re
import sys
from pathlib import Path
text = Path(sys.argv[1]).read_text(encoding="utf-8")
matches = re.findall(r'^PINNED_CERT_SHA256 = "([0-9a-f]{64})"\s*$', text, flags=re.MULTILINE)
if len(matches) != 1:
    raise SystemExit("production pinned certificate declaration not found exactly once")
print(matches[0])
PY
)" || fail "cannot read production certificate pin"
[ "$production_pin" = "$EXPECTED_PRODUCTION_PIN" ] || fail "production certificate pin changed unexpectedly: $production_pin"

# Compatibility gate: the external artifact must be the expected unsigned 1.1 release build.
badging="$("$aapt2" dump badging "$unsigned_apk")" || fail "aapt2 cannot read input APK"
if ! printf '%s\n' "$badging" | grep -Fq -- "package: name='$EXPECTED_PACKAGE' versionCode='$EXPECTED_VERSION_CODE' versionName='$EXPECTED_VERSION_NAME'"; then
  fail "input APK is not package $EXPECTED_PACKAGE versionCode $EXPECTED_VERSION_CODE versionName $EXPECTED_VERSION_NAME"
fi
printf '%s\n' "$badging" | grep -Fxq -- "sdkVersion:'28'" || fail "input APK minSdk is not 28"
printf '%s\n' "$badging" | grep -Fxq -- "targetSdkVersion:'34'" || fail "input APK targetSdk is not 34"
if unsigned_check="$("$apksigner" verify --verbose --print-certs "$unsigned_apk" 2>&1)"; then
  fail "input APK is already signed; expected an unsigned release build"
fi
if ! printf '%s\n' "$unsigned_check" | grep -Fq -- "DOES NOT VERIFY"; then
  fail "input APK did not fail apksigner verification as an unsigned build"
fi

make_fixture() {
  local dir="$1"
  mkdir -p "$dir/app/src/main/assets" "$dir/app/src/main/res" "$dir/app/src/release"
  cp "$repo_root/.gitignore" "$dir/.gitignore"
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

fixture="$tmp_root/fixture-repo"
make_fixture "$fixture"

gen_signer() {
  local key="$1" pass="$2"
  keytool -genkeypair \
    -keystore "$key" -storetype PKCS12 -storepass "$pass" -keypass "$pass" \
    -alias masach-fixture -keyalg RSA -keysize 2048 -validity 30 \
    -dname "CN=Masach Release Check Ephemeral Test Fixture" -noprompt \
    >"$tmp_root/keytool.log" 2>&1 || {
      cat "$tmp_root/keytool.log" >&2
      fail "keytool failed to create ephemeral test-only key"
    }
}

sign_apk() {
  local input="$1" key="$2" pass="$3" output="$4"
  if ! "$apksigner" sign \
    --ks "$key" --ks-key-alias masach-fixture \
    --ks-pass "pass:$pass" --key-pass "pass:$pass" \
    --out "$output" "$input" >"$tmp_root/apksigner-sign.log" 2>&1; then
    cat "$tmp_root/apksigner-sign.log" >&2
    fail "apksigner sign failed for $output"
  fi
  "$apksigner" verify --verbose --print-certs "$output" >"$tmp_root/apksigner-verify.log" 2>&1 \
    || fail "apksigner verify failed for freshly signed $output"
}

cert_digest() {
  local apk="$1" digest
  digest="$("$apksigner" verify --verbose --print-certs "$apk" \
    | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
  printf '%s\n' "$digest" | grep -Eq '^[0-9a-f]{64}$' || fail "cannot extract signer digest from $apk"
  printf '%s\n' "$digest"
}

key1="$tmp_root/test-key-1.p12"
key2="$tmp_root/test-key-2.p12"
pass1="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
pass2="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
gen_signer "$key1" "$pass1"
gen_signer "$key2" "$pass2"

# Ephemeral public-only update trust anchor fixtures (never production data).
for bits_name in "1:2048" "2:2048"; do
  name="${bits_name%%:*}"
  bits="${bits_name##*:}"
  openssl genpkey -algorithm RSA -pkeyopt "rsa_keygen_bits:$bits" \
    -out "$tmp_root/anchor-ephemeral-$name.pem" >/dev/null 2>&1 \
    || fail "openssl failed to create ephemeral anchor test key $name"
  openssl pkey -in "$tmp_root/anchor-ephemeral-$name.pem" -pubout -outform DER \
    -out "$tmp_root/anchor-ephemeral-$name.der" >/dev/null 2>&1 \
    || fail "openssl failed to export ephemeral anchor public key $name"
done
anchor_dir="$tmp_root/anchor-fixtures"
mkdir -p "$anchor_dir"
python3 - "$tmp_root" "$anchor_dir" <<'PY'
import base64
import sys
from pathlib import Path

root = Path(sys.argv[1])
out = Path(sys.argv[2])
der1 = (root / "anchor-ephemeral-1.der").read_bytes()
der2 = (root / "anchor-ephemeral-2.der").read_bytes()

def b64(der: bytes) -> str:
    return base64.b64encode(der).decode("ascii")

(out / "valid.txt").write_bytes(
    f"keyId=tv-update-test-1\nspkiDerBase64={b64(der1)}\n".encode("ascii")
)
(out / "valid-other.txt").write_bytes(
    f"keyId=tv-update-test-2\nspkiDerBase64={b64(der2)}\n".encode("ascii")
)
PY
anchor_fixture="$tmp_root/fixture-repo-anchor"
cp -a "$fixture" "$anchor_fixture"
mkdir -p "$anchor_fixture/app/src/main/assets/update"
cp "$anchor_dir/valid.txt" \
  "$anchor_fixture/app/src/main/assets/update/metadata-trust-anchor.txt"
commit_fixture "$anchor_fixture" "fixture update trust anchor"

fixture_head="$(git -C "$fixture" rev-parse HEAD)"
anchor_fixture_head="$(git -C "$anchor_fixture" rev-parse HEAD)"
mut_dir="$tmp_root/mutated-unsigned"
mkdir -p "$mut_dir"
python3 - "$unsigned_apk" "$mut_dir" "$fixture_head" "$anchor_dir" "$anchor_fixture_head" <<'PY'
import json
import sys
import zipfile
from pathlib import Path

source = Path(sys.argv[1])
out_dir = Path(sys.argv[2])
head = sys.argv[3]
anchor_dir = Path(sys.argv[4])
anchor_head = sys.argv[5]
metadata_entry = "assets/masach/build-metadata.json"
anchor_entry = "assets/update/metadata-trust-anchor.txt"

with zipfile.ZipFile(source) as archive:
    entries = [
        (info, archive.read(info.filename))
        for info in archive.infolist()
        if info.filename != metadata_entry
    ]
    manifest = archive.read("AndroidManifest.xml")

def replace_utf16_string(data: bytes, old: str, new: str) -> bytes:
    if len(old) != len(new):
        raise SystemExit(f"replacement length changed: {old!r} -> {new!r}")
    needle = old.encode("utf-16le") + b"\x00\x00"
    if data.count(needle) != 1:
        raise SystemExit(f"expected exactly one manifest string {old!r}, found {data.count(needle)}")
    return data.replace(needle, new.encode("utf-16le") + b"\x00\x00")

def metadata_bytes(
    omit: str | None = None,
    base_head: str | None = None,
    **overrides: object,
) -> bytes:
    data = {
        "schema": 1,
        "package": "io.github.davidrotner.masach",
        "versionName": "1.1.0",
        "versionCode": 2,
        "channel": "stable",
        "revision": base_head or head,
    }
    data.update(overrides)
    if omit is not None:
        data.pop(omit)
    return (json.dumps(data, separators=(",", ":")) + "\n").encode("utf-8")

def write_variant(
    filename: str,
    replacements: dict[str, bytes],
    additions: dict[str, bytes] | None = None,
    include_metadata: bool = True,
    base_head: str | None = None,
) -> None:
    dest = out_dir / filename
    final_additions = {}
    if include_metadata:
        final_additions[metadata_entry] = metadata_bytes(base_head=base_head)
    final_additions.update(additions or {})
    with zipfile.ZipFile(dest, "w") as archive:
        for info, data in entries:
            if info.filename in replacements:
                data = replacements[info.filename]
            clone = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            clone.compress_type = info.compress_type
            clone.external_attr = info.external_attr
            clone.internal_attr = info.internal_attr
            clone.create_system = info.create_system
            archive.writestr(clone, data)
        for name, data in final_additions.items():
            archive.writestr(name, data)
write_variant(
    "wrong-package.apk",
    {"AndroidManifest.xml": replace_utf16_string(manifest, "io.github.davidrotner.masach", "io.github.davidrotner.masacX")},
)
write_variant(
    "wrong-version-mismatch.apk",
    {"AndroidManifest.xml": replace_utf16_string(manifest, "1.1.0", "1.2.0")},
)
write_variant(
    "wrong-version-nonmonotonic.apk",
    {"AndroidManifest.xml": replace_utf16_string(manifest, "1.1.0", "1.0.0")},
)
write_variant(
    "wrong-license.apk",
    {"assets/licenses/OFL-1.1.txt": b"tampered fixture license\n"},
)
write_variant(
    "wrong-wallpaper.apk",
    {"assets/wallpapers/w1_horizon.jpg": b"tampered fixture wallpaper\n"},
)
font_name = next(info.filename for info, _ in entries if info.filename.startswith("res/") and info.filename.endswith(".ttf"))
write_variant("wrong-font.apk", {font_name: b"tampered fixture font\n"})
write_variant(
    "unexpected-asset.apk",
    {},
    {"assets/unexpected-fixture.txt": b"unexpected fixture asset\n"},
)
write_variant(
    "valid-metadata.apk",
    {},
    {metadata_entry: metadata_bytes()},
)
write_variant(
    "wrong-channel.apk",
    {},
    {metadata_entry: metadata_bytes(channel="beta")},
)
write_variant(
    "wrong-revision.apk",
    {},
    {metadata_entry: metadata_bytes(revision="0" * 40)},
)
write_variant("missing-metadata.apk", {}, include_metadata=False)
write_variant("malformed-metadata.apk", {}, {metadata_entry: b"{not-json\n"})
write_variant(
    "missing-key-metadata.apk",
    {},
    {metadata_entry: metadata_bytes(omit="revision")},
)
anchor_valid = (anchor_dir / "valid.txt").read_bytes()
anchor_other = (anchor_dir / "valid-other.txt").read_bytes()
write_variant(
    "valid-anchor.apk",
    {},
    {anchor_entry: anchor_valid},
    base_head=anchor_head,
)
write_variant(
    "valid-anchor-other.apk",
    {},
    {anchor_entry: anchor_other},
    base_head=anchor_head,
)
write_variant(
    "anchor-fixture-no-anchor.apk",
    {},
    {},
    base_head=anchor_head,
)
write_variant(
    "apk-only-anchor.apk",
    {},
    {anchor_entry: anchor_valid},
    base_head=head,
)
write_variant(
    "unexpected-update-asset.apk",
    {},
    {anchor_entry: anchor_valid, "assets/update/extra-fixture.txt": b"extra\n"},
    base_head=anchor_head,
)
PY


candidate="$tmp_root/candidate-test-signed.apk"
sign_apk "$mut_dir/valid-metadata.apk" "$key1" "$pass1" "$candidate"
test_pin="$(cert_digest "$candidate")"
[ "$test_pin" != "$production_pin" ] || fail "ephemeral test certificate unexpectedly matches production pin"

test_checker_dir="$tmp_root/checker-test"
mkdir -p "$test_checker_dir/scripts"
cp "$production_checker" "$test_checker_dir/scripts/release-check.sh"
cp "$production_py" "$test_checker_dir/scripts/release-check.py"
python3 - "$test_checker_dir/scripts/release-check.py" "$production_pin" "$test_pin" <<'PY'
import sys
from pathlib import Path
path = Path(sys.argv[1])
old_pin, new_pin = sys.argv[2], sys.argv[3]
text = path.read_text(encoding="utf-8")
old = f'PINNED_CERT_SHA256 = "{old_pin}"'
new = f'PINNED_CERT_SHA256 = "{new_pin}"'
if text.count(old) != 1:
    raise SystemExit("temporary checker copy does not contain the production pin exactly once")
path.write_text(text.replace(old, new), encoding="utf-8")
PY
test_checker="$test_checker_dir/scripts/release-check.sh"

passed=0

run_expect_fail() {
  local name="$1" expected="$2" expected_errors="$3"
  shift 3
  local status output count
  if output="$("$@" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  if [ "$status" -eq 0 ]; then
    printf 'FAIL fixture (%s): expected non-zero exit\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if printf '%s\n' "$output" | grep -Fq -- "release-check: PASS"; then
    printf 'FAIL fixture (%s): output reported PASS despite failure\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if ! printf '%s\n' "$output" | grep -Fq -- "release-check: FAIL"; then
    printf 'FAIL fixture (%s): output missing final FAIL line\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if ! printf '%s\n' "$output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (%s): output missing %q\n%s\n' "$name" "$expected" "$output" >&2
    exit 1
  fi
  count="$(printf '%s\n' "$output" | grep -c '^release-check: ERROR ' || true)"
  if [ "$count" -ne "$expected_errors" ]; then
    printf 'FAIL fixture (%s): expected %s error(s), found %s\n%s\n' "$name" "$expected_errors" "$count" "$output" >&2
    exit 1
  fi
  passed=$((passed + 1))
  printf 'PASS fixture: %s\n' "$name"
}

run_expect_pass() {
  local name="$1"
  shift
  local output status expected
  if output="$("$@" 2>&1)"; then
    status=0
  else
    status=$?
  fi
  if [ "$status" -ne 0 ]; then
    printf 'FAIL fixture (%s): expected zero exit, got %s\n%s\n' "$name" "$status" "$output" >&2
    exit 1
  fi
  if printf '%s\n' "$output" | grep -Fq -- "release-check: ERROR"; then
    printf 'FAIL fixture (%s): successful output contains ERROR\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  for expected in \
    "release-check: mode=signed-candidate" \
    "release-check: PASS" \
    "release-check: OK repository tree clean" \
    "release-check: OK APK package $EXPECTED_PACKAGE" \
    "release-check: OK APK version $EXPECTED_VERSION_NAME (code $EXPECTED_VERSION_CODE)" \
    "release-check: OK HOME intent filter present on" \
    "release-check: OK APK signer certificate matches pinned SHA-256 $test_pin" \
    "release-check: OK APK packages all 4 pinned font files" \
    "release-check: OK APK packages all 10 pinned wallpapers" \
    "release-check: OK update trust anchor absent; updates disabled" \
    "release-check: OK APK packaged build metadata matches source and channel 'stable', revision $fixture_head matches clean HEAD"; do
    if ! printf '%s\n' "$output" | grep -Fq -- "$expected"; then
      printf 'FAIL fixture (%s): output missing %q\n%s\n' "$name" "$expected" "$output" >&2
      exit 1
    fi
  done
  if printf '%s\n' "$output" | grep -Fq -- "UNVERIFIABLE"; then
    printf 'FAIL fixture (%s): output still contains UNVERIFIABLE\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  if printf '%s\n' "$output" | grep -Fq -- "SECRET_SENTINEL"; then
    printf 'FAIL fixture (%s): output leaked ignored config content\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  passed=$((passed + 1))
  printf 'PASS fixture: %s\n' "$name"
}

# 1. The same test-signed candidate must be rejected by the unmodified production pin.
run_expect_fail "production pin rejects test-signed candidate" \
  "APK signer certificate SHA-256 $test_pin does not match pinned certificate $production_pin" 1 \
  bash "$production_checker" --repo "$fixture" "$candidate"

# 2. The clean fixture and test-signed candidate must pass end-to-end with the substituted test pin.
run_expect_pass "clean fixture accepted with matching test pin" \
  bash "$test_checker" --repo "$fixture" "$candidate"

# Local ignored personal config (presence only) must not block safe signed
# validation and its sentinel contents must never be printed or read.
local_cfg_fixture="$tmp_root/fixture-with-local-config"
cp -a "$fixture" "$local_cfg_fixture"
printf 'storePassword=SECRET_SENTINEL_DO_NOT_READ\n' > "$local_cfg_fixture/keystore.properties"
printf 'sdk.dir=/tmp/SECRET_SENTINEL_LOCAL\n' > "$local_cfg_fixture/local.properties"
run_expect_pass "signed fixture with ignored personal config passes unread" \
  bash "$test_checker" --repo "$local_cfg_fixture" "$candidate"

# Missing metadata is a hard failure, never an UNVERIFIABLE pass.
missing_metadata_signed="$tmp_root/missing-metadata-signed.apk"
sign_apk "$mut_dir/missing-metadata.apk" "$key1" "$pass1" "$missing_metadata_signed"
run_expect_fail "signed candidate missing metadata rejected" \
  "APK missing required packaged build metadata" 1 \
  bash "$test_checker" --repo "$fixture" "$missing_metadata_signed"

# 3. Wrong certificate: same APK content, second ephemeral test key.
wrong_cert_signed="$tmp_root/wrong-cert-signed.apk"
sign_apk "$mut_dir/valid-metadata.apk" "$key2" "$pass2" "$wrong_cert_signed"
wrong_cert_pin="$(cert_digest "$wrong_cert_signed")"
run_expect_fail "wrong certificate rejected by matching test pin" \
  "APK signer certificate SHA-256 $wrong_cert_pin does not match pinned certificate $test_pin" 1 \
  bash "$test_checker" --repo "$fixture" "$wrong_cert_signed"

sign_mutated_and_check() {
  local name="$1" variant="$2" expected="$3" expected_errors="$4"
  local signed="$tmp_root/${variant%.apk}-signed.apk"
  sign_apk "$mut_dir/$variant" "$key1" "$pass1" "$signed"
  run_expect_fail "$name" "$expected" "$expected_errors" \
    bash "$test_checker" --repo "$fixture" "$signed"
}

sign_mutated_and_check "wrong package rejected" "wrong-package.apk" \
  "APK package is 'io.github.davidrotner.masacX', expected 'io.github.davidrotner.masach'" 2
sign_mutated_and_check "wrong version (source mismatch) rejected" "wrong-version-mismatch.apk" \
  "APK versionName 1.2.0 does not match source versionName 1.1.0" 1
sign_mutated_and_check "wrong version (non-monotonic) rejected" "wrong-version-nonmonotonic.apk" \
  "APK versionName 1.0.0 is not monotonic: must be greater than baseline 1.0.0" 2
sign_mutated_and_check "wrong license asset rejected" "wrong-license.apk" \
  "APK license/notice mismatch for assets/licenses/OFL-1.1.txt" 1
sign_mutated_and_check "wrong wallpaper asset rejected" "wrong-wallpaper.apk" \
  "APK wallpaper mismatch for assets/wallpapers/w1_horizon.jpg" 1
sign_mutated_and_check "wrong font asset rejected" "wrong-font.apk" \
  "APK font assets do not match the 4 pinned fonts" 1
sign_mutated_and_check "unexpected asset rejected" "unexpected-asset.apk" \
  "APK contains unexpected asset: assets/unexpected-fixture.txt" 1
sign_mutated_and_check "wrong packaged channel rejected" "wrong-channel.apk" \
  "APK packaged release channel is 'beta', expected 'stable'" 1
sign_mutated_and_check "wrong packaged revision rejected" "wrong-revision.apk" \
  "APK packaged git revision 0000000000000000000000000000000000000000 does not match clean Git HEAD $fixture_head" 1
sign_mutated_and_check "malformed packaged metadata rejected" "malformed-metadata.apk" \
  "APK packaged build metadata is not strict UTF-8 JSON" 1
sign_mutated_and_check "packaged metadata missing key rejected" "missing-key-metadata.apk" \
  "APK packaged build metadata must contain exactly keys" 1

# Valid packaged metadata contract matches source and clean fixture HEAD and
# leaves no UNVERIFIABLE markers.
signed_valid_metadata="$tmp_root/valid-metadata-signed.apk"
sign_apk "$mut_dir/valid-metadata.apk" "$key1" "$pass1" "$signed_valid_metadata"
if ! metadata_output="$(bash "$test_checker" --repo "$fixture" "$signed_valid_metadata" 2>&1)"; then
  printf 'FAIL fixture (valid packaged metadata): expected zero exit\n%s\n' "$metadata_output" >&2
  exit 1
fi
for expected in \
  "release-check: PASS" \
  "release-check: OK APK packaged build metadata matches source and channel 'stable', revision $fixture_head matches clean HEAD"; do
  if ! printf '%s\n' "$metadata_output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (valid packaged metadata): output missing %q\n%s\n' "$expected" "$metadata_output" >&2
    exit 1
  fi
done
if printf '%s\n' "$metadata_output" | grep -Fq -- "UNVERIFIABLE"; then
  printf 'FAIL fixture (valid packaged metadata): output still marked unverifiable\n%s\n' "$metadata_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: valid packaged build metadata accepted\n'

# CI unsigned mode: valid unsigned artifact with matching metadata passes
# structural checks but is explicitly not signed approval.
if ! ci_unsigned_output="$(bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/valid-metadata.apk" 2>&1)"; then
  printf 'FAIL fixture (valid unsigned CI artifact): expected zero exit\n%s\n' "$ci_unsigned_output" >&2
  exit 1
fi
for expected in \
  "release-check: mode=ci-unsigned" \
  "release-check: PASS" \
  "release-check: NOTE unsigned CI artifact only; signed release approval still requires the signed-candidate gate and pinned certificate" \
  "release-check: OK apksigner confirms unsigned CI artifact (Missing META-INF/MANIFEST.MF)" \
  "release-check: OK APK package $EXPECTED_PACKAGE" \
  "release-check: OK APK version $EXPECTED_VERSION_NAME (code $EXPECTED_VERSION_CODE)" \
  "release-check: OK HOME intent filter present on" \
  "release-check: OK APK packages all 4 pinned font files" \
  "release-check: OK APK packages all 10 pinned wallpapers" \
  "release-check: OK update trust anchor absent; updates disabled" \
  "release-check: OK APK packaged build metadata matches source and channel 'stable', revision $fixture_head matches clean HEAD"; do
  if ! printf '%s\n' "$ci_unsigned_output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (valid unsigned CI artifact): output missing %q\n%s\n' "$expected" "$ci_unsigned_output" >&2
    exit 1
  fi
done
if printf '%s\n' "$ci_unsigned_output" | grep -Fq -- "UNVERIFIABLE"; then
  printf 'FAIL fixture (valid unsigned CI artifact): output contains UNVERIFIABLE\n%s\n' "$ci_unsigned_output" >&2
  exit 1
fi
if printf '%s\n' "$ci_unsigned_output" | grep -Fq -- "ERROR"; then
  printf 'FAIL fixture (valid unsigned CI artifact): output contains ERROR\n%s\n' "$ci_unsigned_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: valid unsigned CI artifact verified separately from signed approval\n'
run_expect_fail "CI unsigned missing metadata rejected" \
  "APK missing required packaged build metadata" 1 \
  bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/missing-metadata.apk"

run_expect_fail "CI unsigned gate rejects signed artifact" \
  "CI release artifact is signed; unsigned CI artifact required (signed approval is a separate gate)" 4 \
  bash "$production_checker" --ci-unsigned --repo "$fixture" "$candidate"

run_ci_unsigned_fail() {
  local name="$1" variant="$2" expected="$3" expected_errors="$4"
  run_expect_fail "$name" "$expected" "$expected_errors" \
    bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/$variant"
}

run_ci_unsigned_fail "CI unsigned rejects wrong package" "wrong-package.apk" \
  "APK package is 'io.github.davidrotner.masacX', expected 'io.github.davidrotner.masach'" 2
run_ci_unsigned_fail "CI unsigned rejects version mismatch" "wrong-version-mismatch.apk" \
  "APK versionName 1.2.0 does not match source versionName 1.1.0" 1
run_ci_unsigned_fail "CI unsigned rejects non-monotonic version" "wrong-version-nonmonotonic.apk" \
  "APK versionName 1.0.0 is not monotonic: must be greater than baseline 1.0.0" 2
run_ci_unsigned_fail "CI unsigned rejects mismatched license" "wrong-license.apk" \
  "APK license/notice mismatch for assets/licenses/OFL-1.1.txt" 1
run_ci_unsigned_fail "CI unsigned rejects mismatched wallpaper" "wrong-wallpaper.apk" \
  "APK wallpaper mismatch for assets/wallpapers/w1_horizon.jpg" 1
run_ci_unsigned_fail "CI unsigned rejects mismatched font" "wrong-font.apk" \
  "APK font assets do not match the 4 pinned fonts" 1
run_ci_unsigned_fail "CI unsigned rejects unexpected asset" "unexpected-asset.apk" \
  "APK contains unexpected asset: assets/unexpected-fixture.txt" 1
run_ci_unsigned_fail "CI unsigned rejects wrong packaged channel" "wrong-channel.apk" \
  "APK packaged release channel is 'beta', expected 'stable'" 1
run_ci_unsigned_fail "CI unsigned rejects wrong packaged revision" "wrong-revision.apk" \
  "APK packaged git revision 0000000000000000000000000000000000000000 does not match clean Git HEAD $fixture_head" 1
run_ci_unsigned_fail "CI unsigned rejects malformed packaged metadata" "malformed-metadata.apk" \
  "APK packaged build metadata is not strict UTF-8 JSON" 1
run_ci_unsigned_fail "CI unsigned rejects metadata missing key" "missing-key-metadata.apk" \
  "APK packaged build metadata must contain exactly keys" 1

# CI unsigned works without the substituted checker: valid packaged metadata passes.
ci_metadata_output="$(bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/valid-metadata.apk" 2>&1)" || {
  printf 'FAIL fixture (CI unsigned valid metadata): expected zero exit\n%s\n' "$ci_metadata_output" >&2
  exit 1
}
if ! printf '%s\n' "$ci_metadata_output" | grep -Fq -- \
  "release-check: OK APK packaged build metadata matches source and channel 'stable', revision $fixture_head matches clean HEAD"; then
  printf 'FAIL fixture (CI unsigned valid metadata): metadata note missing\n%s\n' "$ci_metadata_output" >&2
  exit 1
fi
if printf '%s\n' "$ci_metadata_output" | grep -Fq -- "UNVERIFIABLE"; then
  printf 'FAIL fixture (CI unsigned valid metadata): output still marked unverifiable\n%s\n' "$ci_metadata_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: CI unsigned accepted valid packaged metadata\n'

# Tool failure vs valid unsigned: crashing/ambiguous/missing apksigner must fail
# closed as tool errors, never as proof that the artifact is unsigned.
fake_ci_sdk="$tmp_root/fake-ci-sdk"
mkdir -p "$fake_ci_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$fake_ci_sdk/build-tools/34.0.0/aapt2"

crash_ci_sdk="$tmp_root/fake-ci-sdk-crash"
mkdir -p "$crash_ci_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$crash_ci_sdk/build-tools/34.0.0/aapt2"
cat > "$crash_ci_sdk/build-tools/34.0.0/apksigner" <<'EOF'
#!/usr/bin/env bash
exit 139
EOF
chmod +x "$crash_ci_sdk/build-tools/34.0.0/apksigner"
run_expect_fail "CI unsigned crashing apksigner is a tool error" \
  "apksigner tool failure (unsigned CI check)" 1 \
  env ANDROID_HOME="$crash_ci_sdk" ANDROID_SDK_ROOT="$crash_ci_sdk" PATH=/usr/bin:/bin \
    bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/valid-metadata.apk"

ambiguous_ci_sdk="$tmp_root/fake-ci-sdk-ambiguous"
mkdir -p "$ambiguous_ci_sdk/build-tools/34.0.0"
ln -s "$sdk_dir/build-tools/34.0.0/aapt2" "$ambiguous_ci_sdk/build-tools/34.0.0/aapt2"
cat > "$ambiguous_ci_sdk/build-tools/34.0.0/apksigner" <<'EOF'
#!/usr/bin/env bash
printf 'DOES NOT VERIFY\n'
exit 1
EOF
chmod +x "$ambiguous_ci_sdk/build-tools/34.0.0/apksigner"
run_expect_fail "CI unsigned ambiguous apksigner output fails closed" \
  "ambiguous apksigner output (unsigned CI check)" 1 \
  env ANDROID_HOME="$ambiguous_ci_sdk" ANDROID_SDK_ROOT="$ambiguous_ci_sdk" PATH=/usr/bin:/bin \
    bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/valid-metadata.apk"

run_expect_fail "CI unsigned missing apksigner fails closed" \
  "Android SDK tool not found: apksigner" 1 \
  env ANDROID_HOME="$fake_ci_sdk" ANDROID_SDK_ROOT="$fake_ci_sdk" PATH=/usr/bin:/bin \
    bash "$production_checker" --ci-unsigned --repo "$fixture" "$mut_dir/valid-metadata.apk"

# --- Update metadata trust anchor end-to-end fixtures (ephemeral public data) ---
valid_anchor_signed="$tmp_root/valid-anchor-signed.apk"
sign_apk "$mut_dir/valid-anchor.apk" "$key1" "$pass1" "$valid_anchor_signed"

check_anchor_pass_output() {
  local name="$1" output="$2" expected_revision="$3"
  shift 3
  if printf '%s\n' "$output" | grep -Fq -- "release-check: ERROR"; then
    printf 'FAIL fixture (%s): successful output contains ERROR\n%s\n' "$name" "$output" >&2
    exit 1
  fi
  for expected in \
    "release-check: PASS" \
    "release-check: OK update trust anchor valid and identical in source and APK (keyId=tv-update-test-1, RSA 2048 bits); updates enabled" \
    "release-check: OK APK packaged build metadata matches source and channel 'stable', revision $expected_revision matches clean HEAD" \
    "$@"; do
    if ! printf '%s\n' "$output" | grep -Fq -- "$expected"; then
      printf 'FAIL fixture (%s): output missing %q\n%s\n' "$name" "$expected" "$output" >&2
      exit 1
    fi
  done
  if printf '%s\n' "$output" | grep -Fq -- "updates disabled"; then
    printf 'FAIL fixture (%s): valid anchor output still says updates disabled\n%s\n' "$name" "$output" >&2
    exit 1
  fi
}

if ! valid_anchor_output="$(bash "$test_checker" --repo "$anchor_fixture" "$valid_anchor_signed" 2>&1)"; then
  printf 'FAIL fixture (valid update anchor signed candidate): expected zero exit\n%s\n' "$valid_anchor_output" >&2
  exit 1
fi
check_anchor_pass_output "valid update anchor signed candidate" \
  "$valid_anchor_output" "$anchor_fixture_head" \
  "release-check: mode=signed-candidate"
passed=$((passed + 1))
printf 'PASS fixture: valid update anchor source/APK accepted with updates enabled\n'

if ! required_anchor_output="$(bash "$test_checker" --require-update-anchor --repo "$anchor_fixture" "$valid_anchor_signed" 2>&1)"; then
  printf 'FAIL fixture (required update anchor signed candidate): expected zero exit\n%s\n' "$required_anchor_output" >&2
  exit 1
fi
check_anchor_pass_output "required update anchor signed candidate" \
  "$required_anchor_output" "$anchor_fixture_head" \
  "release-check: update-anchor=required (update-enabled candidate policy; missing/invalid anchor fails)"
passed=$((passed + 1))
printf 'PASS fixture: required update anchor opt-in flag accepts valid update-enabled candidate\n'

valid_anchor_other_signed="$tmp_root/valid-anchor-other-signed.apk"
sign_apk "$mut_dir/valid-anchor-other.apk" "$key1" "$pass1" "$valid_anchor_other_signed"
run_expect_fail "update anchor source/APK mismatch rejected" \
  "update trust anchor source and APK bytes differ: assets/update/metadata-trust-anchor.txt" 1 \
  bash "$test_checker" --repo "$anchor_fixture" "$valid_anchor_other_signed"

anchor_no_asset_signed="$tmp_root/anchor-fixture-no-anchor-signed.apk"
sign_apk "$mut_dir/anchor-fixture-no-anchor.apk" "$key1" "$pass1" "$anchor_no_asset_signed"
run_expect_fail "one-sided update anchor missing from APK rejected" \
  "update trust anchor is one-sided: present in source but missing from APK: assets/update/metadata-trust-anchor.txt" 1 \
  bash "$test_checker" --repo "$anchor_fixture" "$anchor_no_asset_signed"

apk_only_anchor_signed="$tmp_root/apk-only-anchor-signed.apk"
sign_apk "$mut_dir/apk-only-anchor.apk" "$key1" "$pass1" "$apk_only_anchor_signed"
run_expect_fail "one-sided update anchor missing from source rejected" \
  "update trust anchor is one-sided: present in APK but missing from source: assets/update/metadata-trust-anchor.txt" 1 \
  bash "$test_checker" --repo "$fixture" "$apk_only_anchor_signed"

run_expect_fail "required update anchor absent signed candidate rejected" \
  "update trust anchor required (--require-update-anchor) but absent from source and APK: assets/update/metadata-trust-anchor.txt; updates disabled" 1 \
  bash "$test_checker" --require-update-anchor --repo "$fixture" "$candidate"

unexpected_update_asset_signed="$tmp_root/unexpected-update-asset-signed.apk"
sign_apk "$mut_dir/unexpected-update-asset.apk" "$key1" "$pass1" "$unexpected_update_asset_signed"
run_expect_fail "unexpected asset under assets/update rejected" \
  "APK contains unexpected asset: assets/update/extra-fixture.txt" 1 \
  bash "$test_checker" --repo "$anchor_fixture" "$unexpected_update_asset_signed"

if ! anchor_ci_output="$(bash "$production_checker" --ci-unsigned --require-update-anchor --repo "$anchor_fixture" "$mut_dir/valid-anchor.apk" 2>&1)"; then
  printf 'FAIL fixture (CI unsigned valid required update anchor): expected zero exit\n%s\n' "$anchor_ci_output" >&2
  exit 1
fi
check_anchor_pass_output "CI unsigned valid required update anchor" \
  "$anchor_ci_output" "$anchor_fixture_head" \
  "release-check: mode=ci-unsigned" \
  "release-check: update-anchor=required (update-enabled candidate policy; missing/invalid anchor fails)" \
  "release-check: OK apksigner confirms unsigned CI artifact (Missing META-INF/MANIFEST.MF)" \
  "release-check: NOTE unsigned CI artifact only; signed release approval still requires the signed-candidate gate and pinned certificate"
passed=$((passed + 1))
printf 'PASS fixture: CI unsigned valid update anchor accepted only as unsigned CI artifact\n'

run_expect_fail "CI unsigned required update anchor absent rejected" \
  "update trust anchor required (--require-update-anchor) but absent from source and APK: assets/update/metadata-trust-anchor.txt; updates disabled" 1 \
  bash "$production_checker" --ci-unsigned --require-update-anchor --repo "$fixture" "$mut_dir/valid-metadata.apk"

# CI clean-tree validation matches Gradle dirty detection for untracked files
# while ignored build/cache paths remain allowed.
ci_untracked_fixture="$tmp_root/fixture-ci-untracked"
cp -a "$fixture" "$ci_untracked_fixture"
touch "$ci_untracked_fixture/untracked-ci-fixture.txt"
run_expect_fail "CI untracked non-ignored file rejected by clean-tree gate" \
  "CI repository tree is not clean: ?? untracked-ci-fixture.txt" 2 \
  bash "$production_checker" --ci-unsigned --repo "$ci_untracked_fixture" "$mut_dir/valid-metadata.apk"

ci_ignored_fixture="$tmp_root/fixture-ci-ignored"
cp -a "$fixture" "$ci_ignored_fixture"
mkdir -p "$ci_ignored_fixture/build"
printf 'ignored build cache\n' > "$ci_ignored_fixture/build/ignored-cache.tmp"
if ! ci_ignored_output="$(bash "$production_checker" --ci-unsigned --repo "$ci_ignored_fixture" "$mut_dir/valid-metadata.apk" 2>&1)"; then
  printf 'FAIL fixture (CI ignored build path): expected zero exit\n%s\n' "$ci_ignored_output" >&2
  exit 1
fi
for expected in \
  "release-check: PASS" \
  "release-check: OK repository tree clean at"; do
  if ! printf '%s\n' "$ci_ignored_output" | grep -Fq -- "$expected"; then
    printf 'FAIL fixture (CI ignored build path): output missing %q\n%s\n' "$expected" "$ci_ignored_output" >&2
    exit 1
  fi
done
if printf '%s\n' "$ci_ignored_output" | grep -Fq -- "ERROR"; then
  printf 'FAIL fixture (CI ignored build path): output contains ERROR\n%s\n' "$ci_ignored_output" >&2
  exit 1
fi
passed=$((passed + 1))
printf 'PASS fixture: CI ignores gitignored build paths consistently with Gradle\n'

# Read-only guards: no production file or input APK changed, fixture remained clean.
[ "$(sha256sum "$production_checker" | awk '{print $1}')" = "$prod_sh_before" ] || fail "production release-check.sh changed"
[ "$(sha256sum "$production_py" | awk '{print $1}')" = "$prod_py_before" ] || fail "production release-check.py changed"
[ "$(sha256sum "$unsigned_apk" | awk '{print $1}')" = "$input_apk_before" ] || fail "input unsigned APK changed"
[ -z "$(git -C "$fixture" status --porcelain=v1 --untracked-files=all)" ] || fail "fixture repository became dirty"
grep -Fq -- "PINNED_CERT_SHA256 = \"$EXPECTED_PRODUCTION_PIN\"" "$production_py" || fail "production pin was weakened"
if grep -Fq -- "$test_pin" "$production_py" "$production_checker"; then
  fail "ephemeral test pin leaked into production checker files"
fi

printf 'release-check-positive-test.sh: %d positive/negative fixture cases passed\n' "$passed"
printf 'release-check-positive-test.sh: ephemeral test certificate was isolated to %s and removed on exit\n' "$tmp_root"
