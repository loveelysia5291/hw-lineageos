#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Automated Linux / WSL2 / CI build script for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)
# Compiles:
#   1. Huawei-Dev/android_kernel_huawei_everest (branch android@17) + patches 0001..0006
#   2. Huawei-Dev/bootable_uniloader (branch k980) + patch 0001 (BOE DVT2 fallback)
#   3. Flashable kernel_schumann_enforcing.img & kernel_schumann_permissive.img

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
INPUT_SOURCE="${1:-${DTB_OR_ROM_PATH:-}}"

if [[ -z "${INPUT_SOURCE}" || ! -f "${INPUT_SOURCE}" ]]; then
    echo "Usage: $0 </path/to/lineage-24.0-schumann.zip | /path/to/kernel.img | /path/to/dtb>" >&2
    exit 1
fi

WORK_DIR="${WORK_DIR:-/tmp/k980}"
OUT_DIR="${OUT_DIR:-${REPO_ROOT}/out}"
JOBS="${JOBS:-$(nproc --all)}"

mkdir -p "${WORK_DIR}" "${OUT_DIR}"

echo "==> [1/6] Preparing embedded DTB blob from ${INPUT_SOURCE}"
EXTRACTED_DIR="${WORK_DIR}/extracted_boot"
mkdir -p "${EXTRACTED_DIR}"
TEMPLATE_ARGS=()

MAGIC_HEX="$(head -c 4 "${INPUT_SOURCE}" | od -An -tx1 | tr -d ' \n')"
if [[ "${MAGIC_HEX}" == "d00dfeed" ]]; then
    cp -f "${INPUT_SOURCE}" "${EXTRACTED_DIR}/dtb"
    echo "[info] Using raw FDT/DTB file directly: ${INPUT_SOURCE}"
else
    python3 "${SCRIPT_DIR}/kernel_img_tool.py" extract \
        --input "${INPUT_SOURCE}" \
        --out-dir "${EXTRACTED_DIR}"
    TEMPLATE_ARGS=(--template-json "${EXTRACTED_DIR}/header.json")
fi

echo "==> [2/6] Fetching LineageOS prebuilt Clang r416183b + aarch64 GCC 4.9 binutils"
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

echo "==> [3/6] Cloning & patching Huawei-Dev/android_kernel_huawei_everest (android@17)"
KERNEL_SRC="${WORK_DIR}/k"
if [[ ! -d "${KERNEL_SRC}/.git" ]]; then
    git clone --depth=1 -b "android@17" \
        https://github.com/Huawei-Dev/android_kernel_huawei_everest.git \
        "${KERNEL_SRC}"
else
    rm -rf "${KERNEL_SRC}/out"
    git -C "${KERNEL_SRC}" reset --hard HEAD
    git -C "${KERNEL_SRC}" clean -fd
fi

for patch_file in "${REPO_ROOT}/02_kernel_huawei_everest"/000*.patch; do
    echo "  -> Applying $(basename "${patch_file}")"
    git -C "${KERNEL_SRC}" apply --check "${patch_file}"
    git -C "${KERNEL_SRC}" apply "${patch_file}"
done

echo "==> [4/6] Compiling Linux 4.14 Kirin 980 Image (merge_kirin980_defconfig)"
# Use O=out (direct subdirectory of KERNEL_SRC) so Kbuild sets srctree=.. (2 chars),
# avoiding /bin/sh E2BIG ("Argument list too long") on drivers/hisi/modem's ~1,500 -I flags.
KOUT="${KERNEL_SRC}/out"
rm -rf "${KOUT}"
mkdir -p "${KOUT}"

# Match Huawei-Dev BoardConfigCommon.mk (TARGET_KERNEL_CLANG_VERSION := r416183b,
# TARGET_KERNEL_LLVM_BINUTILS := false)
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
)

make "${KERNEL_MAKE_ARGS[@]}" merge_kirin980_defconfig
make "${KERNEL_MAKE_ARGS[@]}" -j"${JOBS}" Image

if [[ ! -f "${KOUT}/arch/arm64/boot/Image" ]]; then
    echo "ERROR: Kernel Image build failed!" >&2
    exit 1
fi

echo "==> [5/6] Cloning, patching & compiling Huawei-Dev/bootable_uniloader (k980 / schumann_defconfig)"
UNILOADER_SRC="${WORK_DIR}/bootable_uniloader"
if [[ ! -d "${UNILOADER_SRC}/.git" ]]; then
    git clone --depth=1 -b "k980" \
        https://github.com/Huawei-Dev/bootable_uniloader.git \
        "${UNILOADER_SRC}"
else
    git -C "${UNILOADER_SRC}" reset --hard HEAD
    git -C "${UNILOADER_SRC}" clean -fd
fi

for patch_file in "${REPO_ROOT}/05_bootable_uniloader"/000*.patch; do
    echo "  -> Applying $(basename "${patch_file}")"
    git -C "${UNILOADER_SRC}" apply --check "${patch_file}"
    git -C "${UNILOADER_SRC}" apply "${patch_file}"
done

if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
    UL_CROSS="aarch64-linux-gnu-"
else
    UL_CROSS="aarch64-linux-android-"
fi

make -C "${UNILOADER_SRC}" ARCH=aarch64 CROSS_COMPILE="${UL_CROSS}" distclean
mkdir -p "${UNILOADER_SRC}/blob"
cp -f "${KOUT}/arch/arm64/boot/Image" "${UNILOADER_SRC}/blob/Image"
cp -f "${EXTRACTED_DIR}/dtb" "${UNILOADER_SRC}/blob/dtb"

make -C "${UNILOADER_SRC}" ARCH=aarch64 CROSS_COMPILE="${UL_CROSS}" schumann_defconfig
make -C "${UNILOADER_SRC}" ARCH=aarch64 CROSS_COMPILE="${UL_CROSS}" -j"${JOBS}"

echo "==> [6/6] Packing flashable Schumann kernel images into ${OUT_DIR}"
cp -f "${KOUT}/arch/arm64/boot/Image" "${OUT_DIR}/Image"
cp -f "${UNILOADER_SRC}/uniLoader.gz" "${OUT_DIR}/uniLoader.gz"

python3 "${SCRIPT_DIR}/kernel_img_tool.py" repack \
    --kernel "${UNILOADER_SRC}/uniLoader.gz" \
    --selinux enforcing \
    "${TEMPLATE_ARGS[@]}" \
    --output "${OUT_DIR}/kernel_schumann_enforcing.img"

python3 "${SCRIPT_DIR}/kernel_img_tool.py" repack \
    --kernel "${UNILOADER_SRC}/uniLoader.gz" \
    --selinux permissive \
    "${TEMPLATE_ARGS[@]}" \
    --output "${OUT_DIR}/kernel_schumann_permissive.img"

(
    cd "${OUT_DIR}"
    sha256sum kernel_schumann_enforcing.img kernel_schumann_permissive.img \
        | tee SHA256SUMS.txt
)

echo "BUILD COMPLETE: ${OUT_DIR}/kernel_schumann_permissive.img & kernel_schumann_enforcing.img"
