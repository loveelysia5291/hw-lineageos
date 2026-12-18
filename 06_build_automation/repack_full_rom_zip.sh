#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Full Recovery-Flashable LineageOS 24 ROM .zip Repacker for Schumann (SCM-W09)
# 1. Replaces boot.img (Enforcing or Permissive)
# 2. Patches vendor.img with complete Schumann userspace & SELinux Enforcing CIL rules
# 3. Patches odm.img and compiles a brand-new, secilc neverallow-verified
#    /odm/etc/selinux/precompiled_sepolicy against the ROM's actual system/system_ext/product CILs!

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

if [[ "$(basename "${NEW_KERNEL_IMG}")" == *"permissive"* ]]; then
    export KERNEL_SELINUX_MODE="permissive"
elif [[ "$(basename "${NEW_KERNEL_IMG}")" == *"enforcing"* ]]; then
    export KERNEL_SELINUX_MODE="enforcing"
else
    export KERNEL_SELINUX_MODE="${KERNEL_SELINUX_MODE:-permissive}"
fi
echo "[info] Repack SELinux mode: ${KERNEL_SELINUX_MODE}"

mkdir -p "$(dirname "${OUT_ZIP}")"
OUT_DIR="$(cd "$(dirname "${OUT_ZIP}")" && pwd)"
OUT_ZIP_ABS="${OUT_DIR}/$(basename "${OUT_ZIP}")"
WORK="$(mktemp -d /tmp/schumann_rom_repack.XXXXXX)"

MNT_VEND=""
MNT_ODM=""
cleanup() {
    [[ -n "${MNT_ODM}" ]] && umount "${MNT_ODM}" 2>/dev/null || true
    [[ -n "${MNT_VEND}" ]] && umount "${MNT_VEND}" 2>/dev/null || true
    rm -rf "${WORK}"
}
trap cleanup EXIT

set_xattr() {
    local target="$1"
    local ctx="$2"
    if command -v setfattr >/dev/null 2>&1; then
        setfattr -n security.selinux -v "${ctx}" "${target}"
    else
        python3 -c 'import os, sys; os.setxattr(sys.argv[1], b"security.selinux", sys.argv[2].encode() + b"\x00")' "${target}" "${ctx}"
    fi
}

echo "==> [1/6] Extracting original ROM archive ${ORIG_ZIP}"
mkdir -p "${WORK}/rom"
unzip -q "${ORIG_ZIP}" -d "${WORK}/rom"

echo "==> [2/6] Replacing kernel image inside ROM package ($(basename "${NEW_KERNEL_IMG}"))"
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
    echo "==> [3/6] Unpacking & patching vendor.new.dat.br -> vendor_fixed.img"
    brotli -d "${WORK}/rom/vendor.new.dat.br" -o "${WORK}/vendor.new.dat"
    python3 "${SCRIPT_DIR}/sdat_tool.py" sdat2img \
        "${WORK}/rom/vendor.transfer.list" \
        "${WORK}/vendor.new.dat" \
        "${WORK}/vendor_raw.img"
    rm -f "${WORK}/vendor.new.dat"

    bash "${SCRIPT_DIR}/patch_vendor_image.sh" \
        "${WORK}/vendor_raw.img" \
        "${WORK}/vendor_fixed.img"
    rm -f "${WORK}/vendor_raw.img"

    # Only recompile /odm/etc/selinux/precompiled_sepolicy in Enforcing mode;
    # in Permissive mode, keep stock odm.new.dat.br untouched (100% identical to proven booting baseline).
    if [[ "${KERNEL_SELINUX_MODE}" == "enforcing" && -f "${WORK}/rom/odm.new.dat.br" && -f "${WORK}/rom/odm.transfer.list" ]]; then
        echo "==> [4/6] Recompiling /odm/etc/selinux/precompiled_sepolicy via secilc (strict neverallow check)"
        brotli -d "${WORK}/rom/odm.new.dat.br" -o "${WORK}/odm.new.dat"
        python3 "${SCRIPT_DIR}/sdat_tool.py" sdat2img \
            "${WORK}/rom/odm.transfer.list" \
            "${WORK}/odm.new.dat" \
            "${WORK}/odm_fixed.img"
        rm -f "${WORK}/odm.new.dat"

        e2fsck -yf "${WORK}/odm_fixed.img" || true
        if tune2fs -l "${WORK}/odm_fixed.img" 2>/dev/null | grep -Eq "Filesystem features:.*\bread-only\b"; then
            tune2fs -O ^read-only "${WORK}/odm_fixed.img" || true
        fi
        if tune2fs -l "${WORK}/odm_fixed.img" 2>/dev/null | grep -q "shared_blocks"; then
            e2fsck -yf -E unshare_blocks "${WORK}/odm_fixed.img" || true
        fi

        MNT_VEND="${WORK}/mnt_vendor"
        MNT_ODM="${WORK}/mnt_odm"
        mkdir -p "${MNT_VEND}" "${MNT_ODM}"
        mount -o loop,ro "${WORK}/vendor_fixed.img" "${MNT_VEND}"
        mount -o loop,rw "${WORK}/odm_fixed.img" "${MNT_ODM}" || {
            truncate -s +8M "${WORK}/odm_fixed.img"
            e2fsck -yf "${WORK}/odm_fixed.img" || true
            resize2fs "${WORK}/odm_fixed.img"
            mount -o loop,rw "${WORK}/odm_fixed.img" "${MNT_ODM}"
        }

        FREE_ODM_KB="$(df -Pk "${MNT_ODM}" | awk 'NR==2 {print $4}')"
        if [[ "${FREE_ODM_KB:-0}" -lt 2048 ]]; then
            umount "${MNT_ODM}"
            truncate -s +8M "${WORK}/odm_fixed.img"
            e2fsck -yf "${WORK}/odm_fixed.img" || true
            resize2fs "${WORK}/odm_fixed.img"
            mount -o loop,rw "${WORK}/odm_fixed.img" "${MNT_ODM}"
        fi

        # Fix relative path typo (`mkdir data/vendor/media` -> `mkdir /data/vendor/media`) in Dolby ODM .rc
        DOLBY_RC="${MNT_ODM}/etc/init/vendor.huawei.hardware.dolby.dms@1.0-service.rc"
        if [[ -f "${DOLBY_RC}" ]]; then
            sed -i 's|mkdir data/vendor/media|mkdir /data/vendor/media|' "${DOLBY_RC}"
            set_xattr "${DOLBY_RC}" "u:object_r:vendor_configs_file:s0"
        fi

        python3 "${SCRIPT_DIR}/compile_split_sepolicy.py" \
            "${WORK}/rom" \
            "${MNT_VEND}/etc/selinux" \
            "${MNT_ODM}/etc/selinux"

        chown 0:0 "${MNT_ODM}/etc/selinux/precompiled_sepolicy"
        chmod 0644 "${MNT_ODM}/etc/selinux/precompiled_sepolicy"
        set_xattr "${MNT_ODM}/etc/selinux/precompiled_sepolicy" "u:object_r:sepolicy_file:s0"
        for sha_f in "${MNT_ODM}"/etc/selinux/precompiled_sepolicy.*.sha256; do
            if [[ -f "${sha_f}" ]]; then
                chown 0:0 "${sha_f}"
                chmod 0644 "${sha_f}"
                set_xattr "${sha_f}" "u:object_r:vendor_configs_file:s0"
            fi
        done

        sync
        umount "${MNT_ODM}"
        MNT_ODM=""
        umount "${MNT_VEND}"
        MNT_VEND=""
        e2fsck -yf "${WORK}/odm_fixed.img" || true

        NEW_ODM_SIZE="$(stat -c%s "${WORK}/odm_fixed.img")"
        if [[ -f "${WORK}/rom/dynamic_partitions_op_list" ]]; then
            sed -i -E "s/^(resize[[:space:]]+odm(_[ab])?[[:space:]]+)[0-9]+/\1${NEW_ODM_SIZE}/" \
                "${WORK}/rom/dynamic_partitions_op_list"
        fi

        mkdir -p "${WORK}/sdat_odm"
        python3 "${SCRIPT_DIR}/sdat_tool.py" img2sdat \
            "${WORK}/odm_fixed.img" \
            "${WORK}/sdat_odm" \
            --prefix odm
        rm -f "${WORK}/odm_fixed.img"
        brotli -q 6 -f "${WORK}/sdat_odm/odm.new.dat" -o "${WORK}/rom/odm.new.dat.br"
        cp -f "${WORK}/sdat_odm/odm.transfer.list" "${WORK}/rom/odm.transfer.list"
        cp -f "${WORK}/sdat_odm/odm.patch.dat" "${WORK}/rom/odm.patch.dat"
        rm -rf "${WORK}/sdat_odm"
    fi

    echo "==> [5/6] Compressing patched vendor_fixed.img -> vendor.new.dat.br"
    NEW_VENDOR_SIZE="$(stat -c%s "${WORK}/vendor_fixed.img")"
    if [[ -f "${WORK}/rom/dynamic_partitions_op_list" ]]; then
        sed -i -E "s/^(resize[[:space:]]+vendor(_[ab])?[[:space:]]+)[0-9]+/\1${NEW_VENDOR_SIZE}/" \
            "${WORK}/rom/dynamic_partitions_op_list"
    fi

    mkdir -p "${WORK}/sdat_out"
    python3 "${SCRIPT_DIR}/sdat_tool.py" img2sdat \
        "${WORK}/vendor_fixed.img" \
        "${WORK}/sdat_out" \
        --prefix vendor
    rm -f "${WORK}/vendor_fixed.img"

    brotli -q 6 -f "${WORK}/sdat_out/vendor.new.dat" -o "${WORK}/rom/vendor.new.dat.br"
    cp -f "${WORK}/sdat_out/vendor.transfer.list" "${WORK}/rom/vendor.transfer.list"
    cp -f "${WORK}/sdat_out/vendor.patch.dat" "${WORK}/rom/vendor.patch.dat"
    rm -rf "${WORK}/sdat_out"
elif [[ -f "${WORK}/rom/vendor.img" ]]; then
    echo "==> [3/6] Patching direct vendor.img inside zip"
    bash "${SCRIPT_DIR}/patch_vendor_image.sh" \
        "${WORK}/rom/vendor.img" \
        "${WORK}/vendor_fixed.img"
    mv -f "${WORK}/vendor_fixed.img" "${WORK}/rom/vendor.img"
else
    echo "[info] No vendor.new.dat.br or vendor.img found in zip; repacking with updated kernel."
fi

echo "==> [6/6] Preparing dual-cert recovery otacerts, repacking & whole-file OTA signing -> ${OUT_ZIP_ABS}"
python3 "${SCRIPT_DIR}/sign_ota_zip.py" --prepare-rom-dir "${WORK}/rom"
rm -f "${OUT_ZIP_ABS}"
(
    cd "${WORK}/rom"
    zip -qry -1 -n .br:.new.dat:.img "${OUT_ZIP_ABS}" .
)
python3 "${SCRIPT_DIR}/sign_ota_zip.py" --sign-zip "${OUT_ZIP_ABS}"

echo "SUCCESS: Signed flashable fixed ROM zip created at ${OUT_ZIP_ABS}"
