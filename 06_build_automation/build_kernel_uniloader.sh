#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Automated Linux / WSL2 / CI build script for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)
# Compiles:
#   1. Huawei-Dev/android_kernel_huawei_kirin980 (branch android@17) + patches 0001..0006
#   2. Built-in SCM_W09_VA FDT (arch/arm64/boot/dts/hisilicon/scm_w09_va.dts -> .builtin_custom_dtb)
#   3. Direct arch/arm64/boot/Image.gz (NO uniLoader — matches Huawei-Dev Schumann architecture)
#   4. Flashable boot_schumann_permissive.img / boot_schumann_enforcing.img
#      (and kernel_schumann_*.img aliases) preserving original ramdisk + AVB0/AVBf footer.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
INPUT_SOURCE="${1:-${DTB_OR_ROM_PATH:-}}"

if [[ -z "${INPUT_SOURCE}" || ! -f "${INPUT_SOURCE}" ]]; then
    echo "Usage: $0 </path/to/lineage-24.0-schumann.zip | /path/to/boot.img | /path/to/kernel.img>" >&2
    exit 1
fi

WORK_DIR="${WORK_DIR:-/tmp/k980}"
OUT_DIR="${OUT_DIR:-${REPO_ROOT}/out}"
JOBS="${JOBS:-$(nproc --all)}"

mkdir -p "${WORK_DIR}" "${OUT_DIR}"

echo "==> [1/5] Extracting boot header, ramdisk & AVB template from ${INPUT_SOURCE}"
EXTRACTED_DIR="${WORK_DIR}/extracted_boot"
rm -rf "${EXTRACTED_DIR}"
mkdir -p "${EXTRACTED_DIR}"
TEMPLATE_ARGS=()

MAGIC_HEX="$(head -c 4 "${INPUT_SOURCE}" | od -An -tx1 | tr -d ' \n')"
if [[ "${MAGIC_HEX}" == "d00dfeed" ]]; then
    if [[ "${ALLOW_EMPTY_RAMDISK:-0}" != "1" ]]; then
        echo "ERROR: ${INPUT_SOURCE} is a raw DTB without Android ramdisk. Provide the original ROM .zip or boot.img/kernel.img so first-stage init ramdisk is preserved." >&2
        exit 1
    fi
    echo "[warn] Raw DTB input provided with ALLOW_EMPTY_RAMDISK=1; boot image will have empty ramdisk."
else
    python3 "${SCRIPT_DIR}/kernel_img_tool.py" extract \
        --input "${INPUT_SOURCE}" \
        --out-dir "${EXTRACTED_DIR}"
    if [[ ! -s "${EXTRACTED_DIR}/ramdisk.bin" && "${ALLOW_EMPTY_RAMDISK:-0}" != "1" ]]; then
        echo "ERROR: Extracted boot template has no ramdisk.bin! Cannot produce bootable Android 17 boot image." >&2
        exit 1
    fi
    TEMPLATE_ARGS=(--template-json "${EXTRACTED_DIR}/header.json")
fi

echo "==> [2/5] Fetching LineageOS prebuilt Clang r416183b + aarch64 GCC 4.9 binutils"
TC_DIR="${WORK_DIR}/toolchains"
mkdir -p "${TC_DIR}"

if [[ ! -x "${TC_DIR}/clang/bin/clang" ]]; then
    rm -rf "${TC_DIR}/clang"
    git clone --depth=1 \
        https://github.com/LineageOS/android_prebuilts_clang_kernel_linux-x86_clang-r416183b.git \
        "${TC_DIR}/clang"
fi

if [[ ! -x "${TC_DIR}/gcc-arm64/bin/aarch64-linux-android-ld" ]]; then
    rm -rf "${TC_DIR}/gcc-arm64"
    git clone --depth=1 \
        https://github.com/LineageOS/android_prebuilts_gcc_linux-x86_aarch64_aarch64-linux-android-4.9.git \
        "${TC_DIR}/gcc-arm64"
fi

export PATH="${TC_DIR}/clang/bin:${TC_DIR}/gcc-arm64/bin:${PATH}"

echo "==> [3/5] Cloning & patching Huawei-Dev/android_kernel_huawei_kirin980 (android@17)"
KERNEL_SRC="${WORK_DIR}/k"
if [[ ! -d "${KERNEL_SRC}/.git" ]]; then
    git clone --depth=1 -b "android@17" \
        https://github.com/Huawei-Dev/android_kernel_huawei_kirin980.git \
        "${KERNEL_SRC}"
else
    rm -rf "${KERNEL_SRC}/out"
    git -C "${KERNEL_SRC}" fetch --depth=1 origin "android@17"
    git -C "${KERNEL_SRC}" checkout -f FETCH_HEAD
    git -C "${KERNEL_SRC}" reset --hard FETCH_HEAD
    git -C "${KERNEL_SRC}" clean -fd
fi

echo "[info] Kernel HEAD: $(git -C "${KERNEL_SRC}" log -1 --oneline)"

for patch_file in "${REPO_ROOT}/02_kernel_huawei_kirin980"/000*.patch; do
    echo "  -> Applying $(basename "${patch_file}")"
    git -C "${KERNEL_SRC}" apply --check "${patch_file}"
    git -C "${KERNEL_SRC}" apply "${patch_file}"
done

echo "==> [4/5] Compiling SCM_W09_VA DTB + Linux 4.14 Kirin 980 Image.gz (merge_kirin980_defconfig)"
# Use O=out (direct subdirectory of KERNEL_SRC) so Kbuild sets srctree=.. (2 chars),
# avoiding /bin/sh E2BIG ("Argument list too long") on drivers/hisi/modem's ~1,500 -I flags.
KOUT="${KERNEL_SRC}/out"
rm -rf "${KOUT}"
mkdir -p "${KOUT}"

BUILTIN_DTS="${KERNEL_SRC}/arch/arm64/boot/dts/hisilicon/scm_w09_va.dts"
BUILTIN_DTB="${KOUT}/scm_w09_va.dtb"

if [[ ! -f "${BUILTIN_DTS}" ]]; then
    echo "ERROR: Missing ${BUILTIN_DTS} in android_kernel_huawei_kirin980 tree!" >&2
    exit 1
fi

dtc -q -I dts -O dtb -p 16384 -o "${BUILTIN_DTB}" "${BUILTIN_DTS}"
echo "[info] Compiled built-in DTB: ${BUILTIN_DTB} ($(stat -c%s "${BUILTIN_DTB}") bytes)"

KERNEL_MAKE_ARGS=(
    -C "${KERNEL_SRC}"
    O=out
    ARCH=arm64
    CC=clang
    HOSTCC=clang
    HOSTCXX=clang++
    CLANG_TRIPLE=aarch64-linux-gnu-
    CROSS_COMPILE=aarch64-linux-android-
    HOSTCFLAGS="-fuse-ld=lld -Wno-unused-command-line-argument"
    KAFLAGS="-DCUSTOM_BUILTIN_DTB_PATH=\"${BUILTIN_DTB}\""
)

make "${KERNEL_MAKE_ARGS[@]}" merge_kirin980_defconfig
make "${KERNEL_MAKE_ARGS[@]}" -j"${JOBS}" Image Image.gz

if [[ ! -f "${KOUT}/arch/arm64/boot/Image.gz" || ! -f "${KOUT}/arch/arm64/boot/Image" ]]; then
    echo "ERROR: Kernel Image.gz build failed!" >&2
    exit 1
fi

if ! grep -aq "SCM_W09_VA" "${KOUT}/arch/arm64/boot/Image"; then
    echo "ERROR: Compiled Image is missing embedded SCM_W09_VA .builtin_custom_dtb!" >&2
    exit 1
fi
echo "[info] Verified embedded SCM_W09_VA .builtin_custom_dtb inside Image ($(stat -c%s "${KOUT}/arch/arm64/boot/Image.gz") bytes gzipped)"

echo "==> [5/5] Packing flashable Schumann boot/kernel images into ${OUT_DIR}"
cp -f "${KOUT}/arch/arm64/boot/Image.gz" "${OUT_DIR}/Image.gz"

python3 "${SCRIPT_DIR}/kernel_img_tool.py" repack \
    --kernel "${KOUT}/arch/arm64/boot/Image.gz" \
    --selinux permissive \
    "${TEMPLATE_ARGS[@]}" \
    --output "${OUT_DIR}/boot_schumann_permissive.img"

python3 "${SCRIPT_DIR}/kernel_img_tool.py" repack \
    --kernel "${KOUT}/arch/arm64/boot/Image.gz" \
    --selinux enforcing \
    "${TEMPLATE_ARGS[@]}" \
    --output "${OUT_DIR}/boot_schumann_enforcing.img"

cp -f "${OUT_DIR}/boot_schumann_permissive.img" "${OUT_DIR}/kernel_schumann_permissive.img"
cp -f "${OUT_DIR}/boot_schumann_enforcing.img" "${OUT_DIR}/kernel_schumann_enforcing.img"

(
    cd "${OUT_DIR}"
    sha256sum \
        boot_schumann_permissive.img \
        boot_schumann_enforcing.img \
        kernel_schumann_permissive.img \
        kernel_schumann_enforcing.img \
        | tee SHA256SUMS.txt
)

echo "BUILD COMPLETE: ${OUT_DIR}/boot_schumann_permissive.img & ${OUT_DIR}/boot_schumann_enforcing.img"
