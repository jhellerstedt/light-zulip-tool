#!/usr/bin/env bash
#
# Required check before a phone-test draft release is treated as publishable.
#
#   scripts/verify-phone-test-apk.sh LOCAL.apk EXPECTED_VERSION_CODE
#   scripts/verify-phone-test-apk.sh LOCAL.apk EXPECTED_VERSION_CODE --against DOWNLOADED.apk
#
# First form: the local Gradle APK must be installable-shaped (signed v3, aligned,
# resources.arsc stored and 4-byte aligned, versionCode matches).
# Second form: also require the re-downloaded draft asset to be byte-identical
# and to pass the same structural checks.
#
# Phone INSTALL_PARSE_FAILED_NOT_APK on v26 and v28 still happened when this
# check would have passed: the GitHub bytes were complete valid APKs. This
# script cannot prove the phone will stage a good copy. It does catch a bad
# local build before upload, and a draft asset that is not the local file.
#
# Exit 0 on pass, 1 on fail, 2 on misuse.

set -Eeuo pipefail

usage() {
    sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
}

[[ $# -ge 2 ]] || usage
LOCAL=$1
EXPECTED_VERSION_CODE=$2
shift 2
AGAINST=
while [[ $# -gt 0 ]]; do
    case "$1" in
        --against) AGAINST=${2:?--against needs a path}; shift 2 ;;
        -h|--help) usage ;;
        *) echo "unknown flag: $1" >&2; exit 2 ;;
    esac
done

ANDROID_HOME=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
BT=
shopt -s nullglob
for dir in \
    ${ANDROID_HOME:+"$ANDROID_HOME"/build-tools}/*/ \
    /home/ubuntu/Android/Sdk/build-tools/*/; do
    [[ -x "${dir}apksigner" && -x "${dir}aapt" && -x "${dir}zipalign" ]] || continue
    BT=${dir%/}
done
shopt -u nullglob
if [[ -z "$BT" ]]; then
    echo "apksigner/aapt/zipalign not found; set ANDROID_HOME" >&2
    exit 2
fi

check_one() {
    local apk=$1
    local label=$2
    local size sha version_code signer_out badging failed=0

    if [[ ! -f "$apk" ]]; then
        echo "FAIL: missing $label APK: $apk" >&2
        return 1
    fi
    case "$apk" in
        *.idsig)
            echo "FAIL: do not verify or upload the .idsig sidecar: $apk" >&2
            return 1
            ;;
    esac

    size=$(stat -c '%s' "$apk")
    sha=$(sha256sum "$apk" | awk '{print $1}')
    echo "OK: $label size $size"
    echo "OK: $label sha256 $sha"

    if ! python3 -c '
import sys, zipfile
path, label = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(path)
bad = z.testzip()
if bad is not None:
    print(f"FAIL: {label} zipfile.testzip bad entry {bad}", file=sys.stderr)
    sys.exit(1)
print(f"OK: {label} zipfile.testzip clean ({len(z.infolist())} entries)")
found = False
for info in z.infolist():
    if info.filename != "resources.arsc":
        continue
    found = True
    if info.compress_type != 0:
        print(f"FAIL: {label} resources.arsc is compressed", file=sys.stderr)
        sys.exit(1)
    with open(path, "rb") as f:
        f.seek(info.header_offset + 26)
        name_len = int.from_bytes(f.read(2), "little")
        extra_len = int.from_bytes(f.read(2), "little")
        data_offset = info.header_offset + 30 + name_len + extra_len
    if data_offset % 4 != 0:
        print(
            f"FAIL: {label} resources.arsc data offset {data_offset} not 4-byte aligned",
            file=sys.stderr,
        )
        sys.exit(1)
    print(f"OK: {label} resources.arsc stored, data_offset {data_offset}, 4-byte aligned")
if not found:
    print(f"FAIL: {label} resources.arsc missing", file=sys.stderr)
    sys.exit(1)
' "$apk" "$label"; then
        failed=1
    fi

    if ! signer_out=$("$BT/apksigner" verify --verbose --print-certs "$apk" 2>&1); then
        echo "FAIL: $label apksigner verify failed" >&2
        echo "$signer_out" >&2
        failed=1
    else
        if grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$signer_out"; then
            echo "OK: $label apksigner v3 true"
        else
            echo "FAIL: $label APK Signature Scheme v3 is not true" >&2
            failed=1
        fi
        if grep -qi 'CN=LightSDK Dev' <<<"$signer_out"; then
            echo "OK: $label signer CN=LightSDK Dev"
        else
            echo "FAIL: $label expected LightSDK Dev certificate" >&2
            failed=1
        fi
    fi

    if "$BT/zipalign" -c 4 "$apk" >/dev/null; then
        echo "OK: $label zipalign -c 4"
    else
        echo "FAIL: $label zipalign -c 4" >&2
        failed=1
    fi

    badging=$("$BT/aapt" dump badging "$apk" 2>/dev/null || true)
    version_code=$(sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)
    if [[ "$version_code" == "$EXPECTED_VERSION_CODE" ]]; then
        echo "OK: $label versionCode $version_code"
    else
        echo "FAIL: $label versionCode want $EXPECTED_VERSION_CODE got ${version_code:-missing}" >&2
        failed=1
    fi

    CHECK_SIZE=$size
    CHECK_SHA=$sha
    return $failed
}

FAILED=0
CHECK_SIZE=
CHECK_SHA=
check_one "$LOCAL" "local" || FAILED=1
LOCAL_SIZE=$CHECK_SIZE
LOCAL_SHA=$CHECK_SHA

if [[ -n "$AGAINST" ]]; then
    check_one "$AGAINST" "download" || FAILED=1
    if [[ -n "$LOCAL_SIZE" && -n "$CHECK_SIZE" ]]; then
        if [[ "$CHECK_SIZE" == "$LOCAL_SIZE" && "$CHECK_SHA" == "$LOCAL_SHA" ]] \
            && cmp -s "$LOCAL" "$AGAINST"; then
            echo "OK: download matches local (size, sha256, cmp)"
        else
            echo "FAIL: download does not match local (local $LOCAL_SIZE $LOCAL_SHA vs download $CHECK_SIZE $CHECK_SHA)" >&2
            FAILED=1
        fi
    fi
fi

if [[ $FAILED -ne 0 ]]; then
    echo "verify-phone-test-apk: FAILED" >&2
    exit 1
fi
echo "verify-phone-test-apk: PASSED"
echo "size=$LOCAL_SIZE"
echo "sha256=$LOCAL_SHA"
