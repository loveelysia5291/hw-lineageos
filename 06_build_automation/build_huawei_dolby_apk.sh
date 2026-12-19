#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Reproducibly compiles 03_device_huawei_schumann/dolby_atmos into a signed
# privileged system APK (HuaweiDolbyAtmos.apk) using standard Android SDK
# build-tools (aapt2, d8, zipalign, apksigner) and javac.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="${REPO_ROOT}/03_device_huawei_schumann/dolby_atmos"
OUT_APK="${1:-${REPO_ROOT}/out/HuaweiDolbyAtmos.apk}"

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
D8_BIN="$(find_sdk_tool d8)" || { echo "ERROR: d8 not found" >&2; exit 1; }
ZIPALIGN_BIN="$(find_sdk_tool zipalign)" || { echo "ERROR: zipalign not found" >&2; exit 1; }
APKSIGNER_BIN="$(find_sdk_tool apksigner)" || { echo "ERROR: apksigner not found" >&2; exit 1; }
PLATFORM_JAR="$(find_android_jar)" || { echo "ERROR: android.jar not found" >&2; exit 1; }

WORK="$(mktemp -d /tmp/huawei_dolby_apk.XXXXXX)"
trap 'rm -rf "${WORK}"' EXIT

mkdir -p "${WORK}/compiled_res" "${WORK}/gen" "${WORK}/classes" "${WORK}/dex"

"${AAPT2_BIN}" compile --dir "${APP_DIR}/res" -o "${WORK}/compiled_res/res.zip"
"${AAPT2_BIN}" link \
    -I "${PLATFORM_JAR}" \
    --manifest "${APP_DIR}/AndroidManifest.xml" \
    --java "${WORK}/gen" \
    -o "${WORK}/unsigned_unaligned.apk" \
    "${WORK}/compiled_res/res.zip"

mapfile -t JAVA_SRCS < <(find "${APP_DIR}/src" "${WORK}/gen" -type f -name "*.java" | sort)
javac --release 11 -encoding UTF-8 \
    -classpath "${PLATFORM_JAR}" \
    -d "${WORK}/classes" \
    "${JAVA_SRCS[@]}"

(
    cd "${WORK}/classes"
    zip -qr "${WORK}/classes.jar" .
)
"${D8_BIN}" --min-api 29 --lib "${PLATFORM_JAR}" --output "${WORK}/dex" "${WORK}/classes.jar"

(
    cd "${WORK}/dex"
    zip -qj "${WORK}/unsigned_unaligned.apk" classes.dex
)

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
echo "[info] Built & signed HuaweiDolbyAtmos.apk: ${OUT_APK} ($(stat -c%s "${OUT_APK}") bytes)"
