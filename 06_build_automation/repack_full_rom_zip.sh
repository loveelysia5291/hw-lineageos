#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Full Recovery-Flashable LineageOS 24 ROM .zip Repacker for Schumann (SCM-W09)
# Uses local zero-dependency 06_build_automation/sdat_tool.py (Python 3.8-3.13 compatible).

set -euo pipefail

if [[ "${EUID}" -ne 0 ]]; then
    echo "ERROR: Run with sudo so patch_vendor_image.sh can preserve ext4 UID/GID and SELinux xattrs." >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ORIG_ZIP="${1:-}"
NEW_KERNEL_IMG="${2:-}"
OUT_ZIP="${3:-}"

if [[ -z "${ORIG_ZIP}" || -z "${NEW_KERNEL_IMG}" || -z "${OUT_ZIP}" ]]; then
    echo "Usage: sudo $0 <orig_rom.zip> <patched_kernel.img> <output_fixed_rom.zip>" >&2
    exit 1
fi

mkdir -p "$(dirname "${OUT_ZIP}")"
OUT_DIR="$(cd "$(dirname "${OUT_ZIP}")" && pwd)"
OUT_ZIP_ABS="${OUT_DIR}/$(basename "${OUT_ZIP}")"
WORK="$(mktemp -d /tmp/schumann_rom_repack.XXXXXX)"
trap 'rm -rf "${WORK}"' EXIT

echo "==> [1/5] Extracting original ROM archive ${ORIG_ZIP}"
mkdir -p "${WORK}/rom"
unzip -q "${ORIG_ZIP}" -d "${WORK}/rom"

echo "==> [2/5] Replacing kernel image inside ROM package"
if [[ -f "${WORK}/rom/boot.img" ]]; then
    cp -f "${NEW_KERNEL_IMG}" "${WORK}/rom/boot.img"
    echo "[info] Replaced boot.img"
elif [[ -f "${WORK}/rom/kernel.img" ]]; then
    cp -f "${NEW_KERNEL_IMG}" "${WORK}/rom/kernel.img"
    echo "[info] Replaced kernel.img"
else
    echo "[info] Placing compiled kernel as boot.img"
    cp -f "${NEW_KERNEL_IMG}" "${WORK}/rom/boot.img"
fi

if [[ -f "${WORK}/rom/vendor.new.dat.br" && -f "${WORK}/rom/vendor.transfer.list" ]]; then
    echo "==> [3/5] Unpacking vendor.new.dat.br -> raw ext4 vendor.img"
    brotli -d "${WORK}/rom/vendor.new.dat.br" -o "${WORK}/vendor.new.dat"
    python3 "${SCRIPT_DIR}/sdat_tool.py" sdat2img \
        "${WORK}/rom/vendor.transfer.list" \
        "${WORK}/vendor.new.dat" \
        "${WORK}/vendor_raw.img"
    rm -f "${WORK}/vendor.new.dat"

    echo "==> [4/5] Applying Schumann userspace & SELinux fixes to vendor.img"
    bash "${SCRIPT_DIR}/patch_vendor_image.sh" \
        "${WORK}/vendor_raw.img" \
        "${OUT_DIR}/vendor_fixed.img"

    NEW_VENDOR_SIZE="$(stat -c%s "${OUT_DIR}/vendor_fixed.img")"
    if [[ -f "${WORK}/rom/dynamic_partitions_op_list" ]]; then
        sed -i -E "s/^(resize[[:space:]]+vendor(_[ab])?[[:space:]]+)[0-9]+/\1${NEW_VENDOR_SIZE}/" \
            "${WORK}/rom/dynamic_partitions_op_list"
    fi

    mkdir -p "${WORK}/sdat_out"
    python3 "${SCRIPT_DIR}/sdat_tool.py" img2sdat \
        "${OUT_DIR}/vendor_fixed.img" \
        "${WORK}/sdat_out" \
        --prefix vendor

    brotli -q 6 -f "${WORK}/sdat_out/vendor.new.dat" -o "${WORK}/rom/vendor.new.dat.br"
    cp -f "${WORK}/sdat_out/vendor.transfer.list" "${WORK}/rom/vendor.transfer.list"
    cp -f "${WORK}/sdat_out/vendor.patch.dat" "${WORK}/rom/vendor.patch.dat"
elif [[ -f "${WORK}/rom/vendor.img" ]]; then
    echo "==> [3/5] Patching direct vendor.img inside zip"
    bash "${SCRIPT_DIR}/patch_vendor_image.sh" \
        "${WORK}/rom/vendor.img" \
        "${OUT_DIR}/vendor_fixed.img"
    cp -f "${OUT_DIR}/vendor_fixed.img" "${WORK}/rom/vendor.img"
else
    echo "[info] No vendor.new.dat.br or vendor.img found in zip; repacking with updated kernel."
fi

echo "==> [5/5] Repacking flashable ROM zip -> ${OUT_ZIP_ABS}"
rm -f "${OUT_ZIP_ABS}"
(
    cd "${WORK}/rom"
    zip -qry -1 -n .br:.new.dat:.img "${OUT_ZIP_ABS}" .
)

(
    cd "${OUT_DIR}"
    [[ -f "vendor_fixed.img" ]] && sha256sum "vendor_fixed.img" >> SHA256SUMS.txt
    sha256sum "$(basename "${OUT_ZIP_ABS}")" >> SHA256SUMS.txt
)
echo "SUCCESS: Flashable fixed ROM zip created at ${OUT_ZIP_ABS}"
