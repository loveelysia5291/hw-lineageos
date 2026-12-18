#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Binary vendor.img patcher for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)

set -euo pipefail

if [[ "${EUID}" -ne 0 ]]; then
    echo "ERROR: Please run with sudo so loop-mounted ext4 permissions and SELinux xattrs are preserved." >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

IN_IMG="${1:-}"
OUT_IMG="${2:-}"

if [[ -z "${IN_IMG}" || -z "${OUT_IMG}" || ! -f "${IN_IMG}" ]]; then
    echo "Usage: sudo $0 </path/to/vendor.img> </path/to/vendor_fixed.img>" >&2
    exit 1
fi

cp -f "${IN_IMG}" "${OUT_IMG}"

FILE_DESC="$(file -b "${OUT_IMG}" || true)"
if [[ "${FILE_DESC}" == *"Android sparse image"* ]]; then
    RAW_TMP="${OUT_IMG}.raw"
    simg2img "${OUT_IMG}" "${RAW_TMP}"
    mv -f "${RAW_TMP}" "${OUT_IMG}"
fi

e2fsck -yf "${OUT_IMG}" || true
if tune2fs -l "${OUT_IMG}" 2>/dev/null | grep -Eq "Filesystem features:.*\bread-only\b"; then
    echo "[info] Clearing ext4 read-only feature flag for rw patching"
    tune2fs -O ^read-only "${OUT_IMG}" || true
fi
if tune2fs -l "${OUT_IMG}" 2>/dev/null | grep -q "shared_blocks"; then
    echo "[info] Unsharing ext4 deduplicated blocks via e2fsck -E unshare_blocks"
    e2fsck -yf -E unshare_blocks "${OUT_IMG}" || true
fi

MNT_DIR="$(mktemp -d /tmp/schumann_vendor.XXXXXX)"
cleanup() {
    umount "${MNT_DIR}" 2>/dev/null || true
    rmdir "${MNT_DIR}" 2>/dev/null || true
}
trap cleanup EXIT

mount -o loop,rw "${OUT_IMG}" "${MNT_DIR}" || {
    echo "[info] Expanding read-only packed ext4 by 16 MiB to enable rw mount..."
    truncate -s +16M "${OUT_IMG}"
    e2fsck -yf "${OUT_IMG}" || true
    resize2fs "${OUT_IMG}"
    if tune2fs -l "${OUT_IMG}" 2>/dev/null | grep -q "shared_blocks"; then
        e2fsck -yf -E unshare_blocks "${OUT_IMG}" || true
    fi
    mount -o loop,rw "${OUT_IMG}" "${MNT_DIR}"
}

# Only grow image if free space is under 4 MiB (preserves exact dynamic partition size otherwise)
FREE_KB="$(df -Pk "${MNT_DIR}" | awk 'NR==2 {print $4}')"
FREE_INODES="$(df -Pi "${MNT_DIR}" | awk 'NR==2 {print $4}')"
if [[ "${FREE_KB:-0}" -lt 4096 || "${FREE_INODES:-0}" -lt 16 ]]; then
    echo "[info] Low headroom (${FREE_KB} KB, ${FREE_INODES} inodes); adding 16 MiB..."
    umount "${MNT_DIR}"
    truncate -s +16M "${OUT_IMG}"
    e2fsck -yf "${OUT_IMG}" || true
    resize2fs "${OUT_IMG}"
    mount -o loop,rw "${OUT_IMG}" "${MNT_DIR}"
fi

set_xattr() {
    local target="$1"
    local ctx="$2"
    if command -v setfattr >/dev/null 2>&1; then
        setfattr -n security.selinux -v "${ctx}" "${target}"
    else
        python3 -c 'import os, sys; os.setxattr(sys.argv[1], b"security.selinux", sys.argv[2].encode() + b"\x00")' "${target}" "${ctx}"
    fi
}

echo "==> [1/5] Installing USB MTP/PTP OS Descriptor & balanced VM/charger init scripts"
mkdir -p "${MNT_DIR}/etc/init/hw"
REPLACED_USB_RC=0
for existing_usb in "${MNT_DIR}"/etc/init/hw/init*usb*.rc; do
    if [[ -f "${existing_usb}" ]]; then
        cp -f "${REPO_ROOT}/03_device_huawei_schumann/overrides/rootdir/etc/init.usb.kirin980.rc" "${existing_usb}"
        chown 0:0 "${existing_usb}"
        chmod 0644 "${existing_usb}"
        set_xattr "${existing_usb}" "u:object_r:vendor_configs_file:s0"
        REPLACED_USB_RC=1
    fi
done
if [[ "${REPLACED_USB_RC}" -eq 0 ]]; then
    cp -f "${REPO_ROOT}/03_device_huawei_schumann/overrides/rootdir/etc/init.usb.kirin980.rc" \
        "${MNT_DIR}/etc/init/hw/init.usb.kirin980.rc"
    chown 0:0 "${MNT_DIR}/etc/init/hw/init.usb.kirin980.rc"
    chmod 0644 "${MNT_DIR}/etc/init/hw/init.usb.kirin980.rc"
    set_xattr "${MNT_DIR}/etc/init/hw/init.usb.kirin980.rc" "u:object_r:vendor_configs_file:s0"
fi

cp -f "${REPO_ROOT}/03_device_huawei_schumann/overrides/rootdir/etc/init.schumann.charger_vm.rc" \
    "${MNT_DIR}/etc/init/init.schumann.charger_vm.rc"
chown 0:0 "${MNT_DIR}/etc/init/init.schumann.charger_vm.rc"
chmod 0644 "${MNT_DIR}/etc/init/init.schumann.charger_vm.rc"
set_xattr "${MNT_DIR}/etc/init/init.schumann.charger_vm.rc" "u:object_r:vendor_configs_file:s0"

echo "==> [2/5] Fixing offline charger trigger in vendor init.*.rc"
for rc_file in "${MNT_DIR}"/etc/init/hw/init.*.rc; do
    [[ -f "${rc_file}" ]] || continue
    sed -i 's/^on property:init\.svc\.vendor\.charger=running/on charger/' "${rc_file}"
    sed -i '/setprop sys\.usb\.configfs 0/d' "${rc_file}"
    sed -i '/setprop persist\.sys\.usb\.config mass_storage/d' "${rc_file}"
    set_xattr "${rc_file}" "u:object_r:vendor_configs_file:s0"
done

echo "==> [3/5] Ensuring /dev/graphics/fb0 0660 system graphics in vendor ueventd.rc"
for uev_file in "${MNT_DIR}/ueventd.rc" "${MNT_DIR}/etc/ueventd.rc"; do
    if [[ -f "${uev_file}" ]] && ! grep -q "^/dev/graphics/fb0[[:space:]]" "${uev_file}"; then
        printf "\n/dev/graphics/fb0\t0660\tsystem\tgraphics\n" >> "${uev_file}"
        set_xattr "${uev_file}" "u:object_r:vendor_configs_file:s0"
    fi
done

echo "==> [4/5] Enabling SurfaceFlinger sync framework in /vendor/build.prop"
if [[ -f "${MNT_DIR}/build.prop" ]]; then
    if grep -q "^ro\.surface_flinger\.running_without_sync_framework=" "${MNT_DIR}/build.prop"; then
        sed -i 's/^ro\.surface_flinger\.running_without_sync_framework=.*/ro.surface_flinger.running_without_sync_framework=false/' "${MNT_DIR}/build.prop"
    else
        printf "\nro.surface_flinger.running_without_sync_framework=false\n" >> "${MNT_DIR}/build.prop"
    fi
    set_xattr "${MNT_DIR}/build.prop" "u:object_r:vendor_file:s0"
fi

echo "==> [5/5] Updating vendor_file_contexts & binary label on android.hardware.health-service.example"
VFC="${MNT_DIR}/etc/selinux/vendor_file_contexts"
if [[ -f "${VFC}" ]]; then
    while IFS= read -r line; do
        line="${line%$'\r'}"
        [[ -z "${line}" || "${line}" =~ ^# ]] && continue
        key="$(awk '{print $1}' <<< "${line}")"
        ctx="$(awk '{print $2}' <<< "${line}")"
        se_type="$(cut -d: -f3 <<< "${ctx}")"
        # Only append file_contexts entries whose SELinux type already exists in
        # the precompiled vendor CIL/contexts so libselinux selabel_open() never rejects
        # custom types (e.g. smartpakit_device) when binary policy was not recompiled.
        if [[ -n "${se_type}" ]] && ! grep -rqw "${se_type}" "${MNT_DIR}/etc/selinux/" 2>/dev/null && [[ "${se_type}" != "hal_health_default_exec" ]]; then
            echo "[info] Skipping ${key} (${se_type} requires full AOSP CIL sepolicy build)"
            continue
        fi
        if ! grep -Fq "${key}" "${VFC}"; then
            printf "%s\n" "${line}" >> "${VFC}"
        fi
    done < "${REPO_ROOT}/04_sepolicy/vendor/file_contexts"
    set_xattr "${VFC}" "u:object_r:file_contexts_file:s0"
fi

if [[ -f "${MNT_DIR}/bin/hw/android.hardware.health-service.example" ]]; then
    set_xattr "${MNT_DIR}/bin/hw/android.hardware.health-service.example" "u:object_r:hal_health_default_exec:s0"
fi

sync
umount "${MNT_DIR}"
trap - EXIT
rmdir "${MNT_DIR}"
e2fsck -yf "${OUT_IMG}" || true

echo "SUCCESS: Patched vendor image written to ${OUT_IMG}"
