#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Reproducibly compiles 03_device_huawei_schumann/tablet_rro into a signed
# static RRO overlay APK (SchumannTabletStringsOverlay.apk) for /product/overlay/.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
RRO_DIR="${REPO_ROOT}/03_device_huawei_schumann/tablet_rro"
OUT_APK="${1:-${REPO_ROOT}/out/SchumannTabletStringsOverlay.apk}"

KEY_PEM="${REPO_ROOT}/06_build_automation/keys/lineage_schumann_ota.key.pem"
CERT_PEM="${REPO_ROOT}/06_build_automation/keys/lineage_schumann_ota.x509.pem"

find_sdk_tool() {
    local name="$1"
    if command -v "${name}" >/dev/null 2>&1; then
        command -v "${name}"
        return 0
    fi
    local sdk_root
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk" "/usr/lib/android-sdk"; do
        [[ -n "${sdk_root}" && -d "${sdk_root}/build-tools" ]] || continue
        local found
        found="$(find -L "${sdk_root}/build-tools" -maxdepth 2 -type f -name "${name}" 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "${found}" && -x "${found}" ]]; then
            echo "${found}"
            return 0
        fi
    done
    return 1
}

find_android_jar() {
    if [[ -n "${ANDROID_JAR:-}" && -f "${ANDROID_JAR}" ]]; then
        echo "${ANDROID_JAR}"
        return 0
    fi
    local sdk_root
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk" "/usr/lib/android-sdk"; do
        [[ -n "${sdk_root}" && -d "${sdk_root}/platforms" ]] || continue
        local found
        found="$(find -L "${sdk_root}/platforms" -maxdepth 2 -type f -name "android.jar" 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "${found}" ]]; then
            echo "${found}"
            return 0
        fi
    done
    return 1
}

AAPT2_BIN="$(find_sdk_tool aapt2)" || { echo "ERROR: aapt2 not found" >&2; exit 1; }
ZIPALIGN_BIN="$(find_sdk_tool zipalign)" || { echo "ERROR: zipalign not found" >&2; exit 1; }
APKSIGNER_BIN="$(find_sdk_tool apksigner)" || { echo "ERROR: apksigner not found" >&2; exit 1; }
PLATFORM_JAR="$(find_android_jar)" || { echo "ERROR: android.jar not found" >&2; exit 1; }

WORK="$(mktemp -d /tmp/schumann_tablet_rro.XXXXXX)"
trap 'rm -rf "${WORK}"' EXIT

mkdir -p "${WORK}/compiled_res"
"${AAPT2_BIN}" compile --dir "${RRO_DIR}/res" -o "${WORK}/compiled_res/res.zip"
"${AAPT2_BIN}" link \
    -I "${PLATFORM_JAR}" \
    --manifest "${RRO_DIR}/AndroidManifest.xml" \
    --no-resource-deduping \
    -o "${WORK}/unsigned_unaligned.apk" \
    "${WORK}/compiled_res/res.zip"

"${ZIPALIGN_BIN}" -f -p 4 "${WORK}/unsigned_unaligned.apk" "${WORK}/unsigned_aligned.apk"

openssl pkcs8 -topk8 -inform PEM -outform DER -nocrypt \
    -in "${KEY_PEM}" -out "${WORK}/signer.pk8"

mkdir -p "$(dirname "${OUT_APK}")"
"${APKSIGNER_BIN}" sign \
    --key "${WORK}/signer.pk8" \
    --cert "${CERT_PEM}" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "${OUT_APK}" \
    "${WORK}/unsigned_aligned.apk"

"${APKSIGNER_BIN}" verify "${OUT_APK}"
echo "[info] Built & signed SchumannTabletStringsOverlay.apk: ${OUT_APK} ($(stat -c%s "${OUT_APK}") bytes)"
