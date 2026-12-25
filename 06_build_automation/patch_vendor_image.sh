#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Binary vendor.img patcher for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)
# Applies full SELinux Enforcing CIL policy, binary xattrs, init service transitions,
# fstab contextmount fixes, USB MTP OS Descriptors, and SurfaceFlinger sync fixes.

set -euo pipefail

if [[ "${EUID}" -ne 0 ]]; then
    echo "ERROR: Please run with sudo so loop-mounted ext4 permissions and SELinux xattrs are preserved." >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

IN_IMG="${1:-}"
OUT_IMG="${2:-}"
SELINUX_MODE="${KERNEL_SELINUX_MODE:-permissive}"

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

echo "==> [1/6] Installing USB MTP/PTP OS Descriptor & balanced VM/charger/restorecon init scripts"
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

echo "==> [1b/6] Installing Kirin 980 EAS/cpuset, PowerHAL, and EMUI 10 audio volume overrides"
for cfg_file in task_profiles.json powerhint.json audio_policy_volumes.xml default_volume_tables.xml; do
    cp -f "${REPO_ROOT}/03_device_huawei_schumann/overrides/etc/${cfg_file}" \
        "${MNT_DIR}/etc/${cfg_file}"
    chown 0:0 "${MNT_DIR}/etc/${cfg_file}"
    chmod 0644 "${MNT_DIR}/etc/${cfg_file}"
    set_xattr "${MNT_DIR}/etc/${cfg_file}" "u:object_r:vendor_configs_file:s0"
done

echo "==> [2/6] Fixing broken vendor init services & Android 17 fstab ext4 contextmount flags"
for rc_file in "${MNT_DIR}"/etc/init/hw/init.*.rc; do
    [[ -f "${rc_file}" ]] || continue
    sed -i 's/^on property:init\.svc\.vendor\.charger=running/on charger/' "${rc_file}"
    sed -i '/setprop sys\.usb\.configfs 0/d' "${rc_file}"
    sed -i '/setprop persist\.sys\.usb\.config mass_storage/d' "${rc_file}"
    set_xattr "${rc_file}" "u:object_r:vendor_configs_file:s0"
done

# Strip duplicate stale `service vendor.charger /vendor/bin/hw_charger -p` (missing binary + forbidden core seclabel)
if [[ -f "${MNT_DIR}/etc/init/hw/init.schumann.rc" ]]; then
    python3 - "${MNT_DIR}/etc/init/hw/init.schumann.rc" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
txt = re.sub(
    r"\nservice\s+vendor\.charger\s+/vendor/bin/hw_charger[^\n]*\n(?:[ \t]+[^\n]*\n)*",
    "\n",
    txt,
)
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
    chown 0:0 "${MNT_DIR}/etc/init/hw/init.schumann.rc"
    chmod 0644 "${MNT_DIR}/etc/init/hw/init.schumann.rc"
    set_xattr "${MNT_DIR}/etc/init/hw/init.schumann.rc" "u:object_r:vendor_configs_file:s0"
fi

# Fix relative executable path in mediacomm@2.1-service.rc (`vendor/bin/...` -> `/vendor/bin/...`)
MEDIACOMM_RC="${MNT_DIR}/etc/init/vendor.huawei.hardware.graphics.mediacomm@2.1-service.rc"
if [[ -f "${MEDIACOMM_RC}" ]]; then
    sed -i 's|^service mediacomm@2\.1-service vendor/bin/|service mediacomm@2.1-service /vendor/bin/|' "${MEDIACOMM_RC}"
    set_xattr "${MEDIACOMM_RC}" "u:object_r:vendor_configs_file:s0"
fi

# Grant supplementary DAC groups to vendor.hisi_init & hisi_bfg so CAP_DAC_OVERRIDE is never needed
if [[ -f "${MNT_DIR}/etc/init/hisi_init.rc" ]]; then
    sed -i 's/^[[:space:]]*group system$/    group system wifi bluetooth/' "${MNT_DIR}/etc/init/hisi_init.rc"
    set_xattr "${MNT_DIR}/etc/init/hisi_init.rc" "u:object_r:vendor_configs_file:s0"
fi
if [[ -f "${MNT_DIR}/etc/init/hw/init.connectivity.kirin980.rc" ]]; then
    sed -i 's/^[[:space:]]*group system wifi$/    group system wifi bluetooth gps/' "${MNT_DIR}/etc/init/hw/init.connectivity.kirin980.rc"
    # Stop oam_hisi 5-second crash loop (fails opening /data/vendor/log/hi110x/bfg_log & triggers flags_health_check)
    sed -i '/^[[:space:]]*start oam_hisi/d; /oam_hisi has started/d' "${MNT_DIR}/etc/init/hw/init.connectivity.kirin980.rc"
    set_xattr "${MNT_DIR}/etc/init/hw/init.connectivity.kirin980.rc" "u:object_r:vendor_configs_file:s0"
fi

# Promote HWComposer (composer@2.2-service) out of cpus=0-3 little-core trap into HighPerformance (0-7)
HWC_RC="${MNT_DIR}/etc/init/android.hardware.graphics.composer@2.2-service.rc"
if [[ -f "${HWC_RC}" ]]; then
    sed -i 's/^[[:space:]]*task_profiles[[:space:]]\+ServiceCapacityLow$/    task_profiles HighPerformance/' "${HWC_RC}"
    chown 0:0 "${HWC_RC}"
    chmod 0644 "${HWC_RC}"
    set_xattr "${HWC_RC}" "u:object_r:vendor_configs_file:s0"
fi

# Match stock EMUI fingerprint@2.2-service priority (foreground cpuset 0-7 + schedtune boost) for responsive unlock
FP_RC="${MNT_DIR}/etc/init/vendor.huawei.hardware.biometrics.fingerprint@2.1-service.rc"
if [[ -f "${FP_RC}" ]]; then
    python3 - "${FP_RC}" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
if re.search(r"^[ \t]*writepid[ \t]+", txt, flags=re.M):
    txt = re.sub(r"^[ \t]*writepid[ \t]+[^\n]*", "    task_profiles HighPerformance", txt, flags=re.M)
elif re.search(r"^[ \t]*task_profiles[ \t]+", txt, flags=re.M):
    txt = re.sub(r"^[ \t]*task_profiles[ \t]+[^\n]*", "    task_profiles HighPerformance", txt, flags=re.M)
else:
    txt = txt.rstrip() + "\n    task_profiles HighPerformance\n"
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
    chown 0:0 "${FP_RC}"
    chmod 0644 "${FP_RC}"
    set_xattr "${FP_RC}" "u:object_r:vendor_configs_file:s0"
fi

# Apply official 9V FCP/PD default protection & synchronized EAS/schedutil/core_ctl tuning in init.kirin980.rc
if [[ -f "${MNT_DIR}/etc/init/hw/init.kirin980.rc" ]]; then
    python3 - "${MNT_DIR}/etc/init/hw/init.kirin980.rc" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
# Keep adaptor_voltage root-only (0640) so LineageOS FastCharge HAL reports supportedModes=0 (STATUS_OK)
# and never resets official 9V/2A 18W FCP/USB-PD charging down to 5V on clean installs
txt = re.sub(r"^[ \t]*(?:chmod|chown)[ \t]+[^\n]*/adaptor_voltage[ \t]*\n?", "", txt, flags=re.M)
# Allow non-system hardware monitors to read gpufreq cur_freq/available_frequencies (matching ddrfreq 0644)
txt = re.sub(
    r"(chmod[ \t]+)660([ \t]+/sys/class/devfreq/gpufreq/(?:cur_freq|available_frequencies))",
    r"\g<1>0644\2",
    txt,
)
# Prevent stock init.kirin980.rc on-boot from enabling EMUI rcc background ZRAM compression
txt = re.sub(r"^[ \t]*write[ \t]+/sys/kernel/rcc/enable[ \t]+1[ \t]*\n?", "", txt, flags=re.M)
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
    chown 0:0 "${MNT_DIR}/etc/init/hw/init.kirin980.rc"
    chmod 0644 "${MNT_DIR}/etc/init/hw/init.kirin980.rc"
    set_xattr "${MNT_DIR}/etc/init/hw/init.kirin980.rc" "u:object_r:vendor_configs_file:s0"
fi

if [[ -f "${MNT_DIR}/etc/fstab.kirin980" ]]; then
    # Use 4 GiB LZ4 ZRAM (~3.6x compression -> ~1.1 GiB RAM) to retain background apps with PSI lmkd guard
    sed -i -E 's/zramsize=80%/zramsize=4294967296/g' "${MNT_DIR}/etc/fstab.kirin980"
    set_xattr "${MNT_DIR}/etc/fstab.kirin980" "u:object_r:vendor_configs_file:s0"
fi

if [[ "${SELINUX_MODE}" == "enforcing" ]]; then
    # Remove Android-9-era read-only `context=u:object_r:*_data_file:s0` mount options on rw ext4 partitions
    # (/splash2, /sec_storage, /mnt/hisee_fs use native ext4 xattrs + immediate `on fs` restorecon_recursive in Enforcing)
    if [[ -f "${MNT_DIR}/etc/fstab.kirin980" ]]; then
        sed -i -E 's/,context=u:object_r:(splash_data_file|teecd_data_file|hisee_data_file):s0//g' "${MNT_DIR}/etc/fstab.kirin980"
        set_xattr "${MNT_DIR}/etc/fstab.kirin980" "u:object_r:vendor_configs_file:s0"
    fi

    if [[ -f "${MNT_DIR}/etc/init/hw/init.kirin980.rc" ]]; then
        python3 - "${MNT_DIR}/etc/init/hw/init.kirin980.rc" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
if "restorecon_recursive /sec_storage" not in txt:
    txt = re.sub(
        r"(^[ \t]*mount_all[ \t]+/vendor/etc/fstab\.kirin980[^\n]*\n)",
        r"\1    restorecon_recursive /splash2\n    restorecon_recursive /sec_storage\n    restorecon_recursive /mnt/hisee_fs\n",
        txt,
        count=1,
        flags=re.M,
    )
# `init.svc.console` is `init_service_status_prop` (forbidden for `vendor_init` in Enforcing)
txt = re.sub(r"^[ \t]*setprop[ \t]+init\.svc\.console[ \t]+stopped[ \t]*\n?", "", txt, flags=re.M)
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
        chown 0:0 "${MNT_DIR}/etc/init/hw/init.kirin980.rc"
        chmod 0644 "${MNT_DIR}/etc/init/hw/init.kirin980.rc"
        set_xattr "${MNT_DIR}/etc/init/hw/init.kirin980.rc" "u:object_r:vendor_configs_file:s0"
    fi
else
    echo "[info] Permissive mode: preserving stock fstab.kirin980 context= mount options for /splash2, /sec_storage, /mnt/hisee_fs"
fi

echo "==> [3/6] Ensuring /dev/graphics/fb0 0660 system graphics in vendor ueventd.rc"
for uev_file in "${MNT_DIR}/ueventd.rc" "${MNT_DIR}/etc/ueventd.rc"; do
    if [[ -f "${uev_file}" ]] && ! grep -q "^/dev/graphics/fb0[[:space:]]" "${uev_file}"; then
        printf "\n/dev/graphics/fb0\t0660\tsystem\tgraphics\n" >> "${uev_file}"
        set_xattr "${uev_file}" "u:object_r:vendor_configs_file:s0"
    fi
done

echo "==> [4/6] Enabling SurfaceFlinger sync & authentic Schumann 3-500 nits brightness config"
mkdir -p "${MNT_DIR}/etc/displayconfig"
chown 0:0 "${MNT_DIR}/etc/displayconfig"
chmod 0755 "${MNT_DIR}/etc/displayconfig"
set_xattr "${MNT_DIR}/etc/displayconfig" "u:object_r:vendor_configs_file:s0"
for ddc_name in display_port_0.xml display_0.xml default.xml; do
    cp -f "${REPO_ROOT}/03_device_huawei_schumann/overrides/displayconfig/default.xml" \
        "${MNT_DIR}/etc/displayconfig/${ddc_name}"
    chown 0:0 "${MNT_DIR}/etc/displayconfig/${ddc_name}"
    chmod 0644 "${MNT_DIR}/etc/displayconfig/${ddc_name}"
    set_xattr "${MNT_DIR}/etc/displayconfig/${ddc_name}" "u:object_r:vendor_configs_file:s0"
done

if [[ -f "${MNT_DIR}/build.prop" ]]; then
    if grep -q "^ro\.surface_flinger\.running_without_sync_framework=" "${MNT_DIR}/build.prop"; then
        sed -i 's/^ro\.surface_flinger\.running_without_sync_framework=.*/ro.surface_flinger.running_without_sync_framework=false/' "${MNT_DIR}/build.prop"
    else
        printf "\nro.surface_flinger.running_without_sync_framework=false\n" >> "${MNT_DIR}/build.prop"
    fi

if [[ "${SELINUX_MODE}" == "enforcing" ]]; then
        # Core-domain properties cannot be set by vendor_init under Treble SELinux Enforcing;
        # strip them from /vendor/build.prop and hand the safe ones off to /system_ext/etc/build.prop.
        # Note: ro.build.version.emui is stripped and intentionally NOT relocated (global EMUI prop
        # stays unset); the Dolby library gets its EMUI 10.1 value via libswdap_quad's GOT hook.
        python3 - "${MNT_DIR}/build.prop" "${VENDOR_RELOCATED_PROPS_OUT:-}" <<'PY'
import sys

build_prop_path = sys.argv[1]
reloc_out_path = sys.argv[2]
core_only_keys = {
    "ro.config.hiaiversion",
    "persist.sys.bt.esco_transport_unit_size",
    "sys.brightness.disable_gamma_conversion",
    "ro.audio.monitorRotation",
    "ro.build.version.emui",
    "persist.vendor.recovery_update",
    "ro.fastbootd.available",
    "ro.hwui.render_ahead",
    "ro.recovery.ui.blank_unblank_on_init",
    "ro.netflix.bsp_rev",
}
relocated = {
    "sys.brightness.disable_gamma_conversion": "true",
    "ro.audio.monitorRotation": "true",
    "dalvik.vm.heaptargetutilization": "0.75",
    "dalvik.vm.heapminfree": "2m",
    "dalvik.vm.heapmaxfree": "8m",
    "aaudio.mmap_policy": "2",
    "aaudio.mmap_exclusive_policy": "1",
    "ro.input.resampling": "0",
}
kept = []
for raw_line in open(build_prop_path, "r", encoding="utf-8", errors="surrogateescape"):
    s = raw_line.rstrip("\r\n")
    if "=" in s and not s.lstrip().startswith("#"):
        k, v = s.split("=", 1)
        if k in core_only_keys:
            if k not in (
                "sys.brightness.disable_gamma_conversion",
                "ro.audio.monitorRotation",
                "ro.build.version.emui",
            ):
                relocated[k] = v
            continue
    kept.append(s)
with open(build_prop_path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fp:
    fp.write("\n".join(kept) + "\n")
if reloc_out_path:
    with open(reloc_out_path, "w", encoding="utf-8", newline="\n") as fp:
        for k, v in relocated.items():
            fp.write(f"{k}={v}\n")
PY
    else
        if grep -q "^sys\.brightness\.disable_gamma_conversion=" "${MNT_DIR}/build.prop"; then
            sed -i 's/^sys\.brightness\.disable_gamma_conversion=.*/sys.brightness.disable_gamma_conversion=true/' "${MNT_DIR}/build.prop"
        else
            printf "sys.brightness.disable_gamma_conversion=true\n" >> "${MNT_DIR}/build.prop"
        fi
        if grep -q "^ro\.audio\.monitorRotation=" "${MNT_DIR}/build.prop"; then
            sed -i 's/^ro\.audio\.monitorRotation=.*/ro.audio.monitorRotation=true/' "${MNT_DIR}/build.prop"
        else
            printf "ro.audio.monitorRotation=true\n" >> "${MNT_DIR}/build.prop"
        fi
        if grep -q "^ro\.input\.resampling=" "${MNT_DIR}/build.prop"; then
            sed -i 's/^ro\.input\.resampling=.*/ro.input.resampling=0/' "${MNT_DIR}/build.prop"
        else
            printf "ro.input.resampling=0\n" >> "${MNT_DIR}/build.prop"
        fi
    fi
    if grep -q "^ro\.hardware\.fingerprint=" "${MNT_DIR}/build.prop"; then
        sed -i 's/^ro\.hardware\.fingerprint=.*/ro.hardware.fingerprint=schumann/' "${MNT_DIR}/build.prop"
    else
        printf "ro.hardware.fingerprint=schumann\n" >> "${MNT_DIR}/build.prop"
    fi
    python3 - "${MNT_DIR}/build.prop" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8", errors="surrogateescape").read()
build_props = {
    "ro.lmk.use_minfree_levels": "false",
    "ro.lmk.thrashing_limit": "150",
    "ro.lmk.thrashing_limit_critical": "450",
    "ro.lmk.swap_compression_ratio": "3",
    "ro.lmk.swap_compression_ratio_div": "1",
    "ro.lmk.swap_free_low_percentage": "5",
    "ro.lmk.psi_partial_stall_ms": "150",
    "ro.lmk.psi_complete_stall_ms": "800",
    "ro.lmk.kill_heaviest_task": "true",
    # Global double-buffering & Kirin HAL low-latency audio path
    "ro.surface_flinger.max_frame_buffer_acquired_buffers": "2",
    "persist.kirin.media.lowlatency.enable": "true",
    # liblog tag levels: silence vendor FPC HAL & audio circular-queue log spam
    # (vendor_init is allowed set_prop(log_tag_prop) in plat_sepolicy.cil)
    "persist.log.tag.fpc_tac": "S",
    "persist.log.tag.fpc_fingerprint_hal": "S",
    "persist.log.tag.asd": "S",
}
for k, v in build_props.items():
    pat = re.compile(rf"^{re.escape(k)}=.*$", re.M)
    if pat.search(txt):
        txt = pat.sub(f"{k}={v}", txt)
    else:
        txt = txt.rstrip("\n") + f"\n{k}={v}\n"
open(p, "w", encoding="utf-8", errors="surrogateescape", newline="\n").write(txt)
PY
    set_xattr "${MNT_DIR}/build.prop" "u:object_r:vendor_file:s0"
fi

echo "==> [4b/6] Building & installing open-source Schumann Fingerprint HAL filter (fingerprint.schumann.so)"
mkdir -p "${MNT_DIR}/lib64/hw"
bash "${SCRIPT_DIR}/build_fingerprint_shim.sh" "${MNT_DIR}/lib64/hw/fingerprint.schumann.so"
chown 0:0 "${MNT_DIR}/lib64/hw/fingerprint.schumann.so"
chmod 0644 "${MNT_DIR}/lib64/hw/fingerprint.schumann.so"
set_xattr "${MNT_DIR}/lib64/hw/fingerprint.schumann.so" "u:object_r:vendor_file:s0"

# Strip raw finger-up/down codes 117/118 (F8/F9) that fp_dev emits on spurious
# finger-detect IRQs; without a consuming KeyHandler, F9 cancels Power button
# short-presses in SingleKeyGestureDetector on lockscreen.
if [[ -f "${MNT_DIR}/usr/keylayout/fingerprint.kl" ]]; then
    sed -i -E '/^key[[:space:]]+(117|118)\b/d' "${MNT_DIR}/usr/keylayout/fingerprint.kl"
    chown 0:0 "${MNT_DIR}/usr/keylayout/fingerprint.kl"
    chmod 0644 "${MNT_DIR}/usr/keylayout/fingerprint.kl"
    set_xattr "${MNT_DIR}/usr/keylayout/fingerprint.kl" "u:object_r:vendor_keylayout_file:s0"
fi

echo "==> [4c/6] Enabling ODM Dolby Atmos Quad wrapper (libswdap_quad -> libhuaweiprocessing.so) & GNSS fixes"
if [[ -f "${MNT_DIR}/etc/audio_effects.xml" ]]; then
    python3 - "${MNT_DIR}/etc/audio_effects.xml" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
if 'name="dap"' not in txt:
    txt = txt.replace(
        "<libraries>\n",
        '<libraries>\n        <library name="dap" path="libhuaweiprocessing.so"/>\n',
        1,
    )
    txt = txt.replace(
        "<effects>\n",
        '<effects>\n        <effect name="dap" library="dap" uuid="9d4921da-8225-4f29-aefa-39537a04bcaa"/>\n',
        1,
    )
else:
    txt = re.sub(r'<library\s+name="dap"\s+path="[^"]*"\s*/>', '<library name="dap" path="libhuaweiprocessing.so"/>', txt)
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
    chown 0:0 "${MNT_DIR}/etc/audio_effects.xml"
    chmod 0644 "${MNT_DIR}/etc/audio_effects.xml"
    set_xattr "${MNT_DIR}/etc/audio_effects.xml" "u:object_r:vendor_configs_file:s0"
fi
mkdir -p "${MNT_DIR}/lib64/soundfx"
cp -f "${REPO_ROOT}/03_device_huawei_schumann/dolby_atmos/swdap_quad/libswdap_quad.so" \
    "${MNT_DIR}/lib64/soundfx/libhuaweiprocessing.so"
chown 0:0 "${MNT_DIR}/lib64/soundfx/libhuaweiprocessing.so"
chmod 0644 "${MNT_DIR}/lib64/soundfx/libhuaweiprocessing.so"
set_xattr "${MNT_DIR}/lib64/soundfx/libhuaweiprocessing.so" "u:object_r:vendor_file:s0"
ln -sfn /odm/lib64/soundfx/libswdap.so "${MNT_DIR}/lib64/soundfx/libswdap.so"
chown -h 0:0 "${MNT_DIR}/lib64/soundfx/libswdap.so"
if command -v setfattr >/dev/null 2>&1; then
    setfattr -h -n security.selinux -v "u:object_r:vendor_file:s0" "${MNT_DIR}/lib64/soundfx/libswdap.so"
else
    python3 -c 'import os, sys; os.setxattr(sys.argv[1], b"security.selinux", b"u:object_r:vendor_file:s0\x00", follow_symlinks=False)' "${MNT_DIR}/lib64/soundfx/libswdap.so"
fi

mkdir -p "${MNT_DIR}/lib64/hw"
cp -f "${REPO_ROOT}/03_device_huawei_schumann/audio_emui10/audio.primary.hisi.so" \
    "${MNT_DIR}/lib64/hw/audio.primary.hisi.so"
chown 0:0 "${MNT_DIR}/lib64/hw/audio.primary.hisi.so"
chmod 0644 "${MNT_DIR}/lib64/hw/audio.primary.hisi.so"
set_xattr "${MNT_DIR}/lib64/hw/audio.primary.hisi.so" "u:object_r:vendor_file:s0"

cp -f "${REPO_ROOT}/03_device_huawei_schumann/audio_emui10/libaudio_custom.so" \
    "${MNT_DIR}/lib64/libaudio_custom.so"
chown 0:0 "${MNT_DIR}/lib64/libaudio_custom.so"
chmod 0644 "${MNT_DIR}/lib64/libaudio_custom.so"
set_xattr "${MNT_DIR}/lib64/libaudio_custom.so" "u:object_r:vendor_file:s0"

if [[ -f "${MNT_DIR}/etc/audio_policy_configuration.xml" ]]; then
    python3 - "${MNT_DIR}/etc/audio_policy_configuration.xml" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
pat = re.compile(
    r'(<mixPort\s+name="primary out"[^>]*>\s*<profile\s+name=""\s+format=")[^"]+("[^>]*?channelMasks=")[^"]+(")',
    re.S,
)
new_txt, count = pat.subn(r'\1AUDIO_FORMAT_PCM_FLOAT\2AUDIO_CHANNEL_OUT_QUAD\3', txt, count=1)
if count == 0:
    print("ERROR: primary out profile not matched in audio_policy_configuration.xml", file=sys.stderr)
    sys.exit(1)

if 'name="lowlatency out"' not in new_txt:
    ll_ports = (
        '\n                <mixPort name="lowlatency out" role="source" flags="AUDIO_OUTPUT_FLAG_FAST">'
        '\n                    <profile name="" format="AUDIO_FORMAT_PCM_FLOAT"'
        '\n                             samplingRates="48000"'
        '\n                             channelMasks="AUDIO_CHANNEL_OUT_STEREO"/>'
        '\n                </mixPort>'
        '\n                <mixPort name="mmap out" role="source" flags="AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_MMAP_NOIRQ">'
        '\n                    <profile name="" format="AUDIO_FORMAT_PCM_16_BIT"'
        '\n                             samplingRates="48000"'
        '\n                             channelMasks="AUDIO_CHANNEL_OUT_STEREO"/>'
        '\n                </mixPort>'
    )
    primary_end = re.compile(r'(<mixPort\s+name="primary out"[^>]*>.*?</mixPort>)', re.S)
    new_txt, mp_cnt = primary_end.subn(r'\1' + ll_ports, new_txt, count=1)
    if mp_cnt == 0:
        print("ERROR: could not insert lowlatency/mmap mixPorts", file=sys.stderr)
        sys.exit(1)

for sink in ("Earpiece", "Speaker", "Wired Headset", "Wired Headphones"):
    rpat = re.compile(rf'(<route\s+type="mix"\s+sink="{re.escape(sink)}"\s+sources=")primary out(")')
    new_txt = rpat.sub(r'\1primary out,lowlatency out,mmap out\2', new_txt)

open(p, "w", encoding="utf-8", newline="\n").write(new_txt)
PY
    chown 0:0 "${MNT_DIR}/etc/audio_policy_configuration.xml"
    chmod 0644 "${MNT_DIR}/etc/audio_policy_configuration.xml"
    set_xattr "${MNT_DIR}/etc/audio_policy_configuration.xml" "u:object_r:vendor_configs_file:s0"
fi

if [[ -f "${MNT_DIR}/etc/gnss/config/gnss_config_hisi.xml" ]]; then
    python3 - "${MNT_DIR}/etc/gnss/config/gnss_config_hisi.xml" <<'PY'
import re, sys
p = sys.argv[1]
txt = open(p, "r", encoding="utf-8").read()
subs = [
    (r'<rmdl_mode\s+value="1"\s*/>', '<rmdl_mode value="0" />'),
    (r'<onoffmode\s+value="1110"\s*/>', '<onoffmode value="0000" />'),
    (r'<agps_msa>1</agps_msa>', '<agps_msa>0</agps_msa>'),
    (r'<agps_msb>1</agps_msb>', '<agps_msb>0</agps_msb>'),
    (r'<ecid>1</ecid>', '<ecid>0</ecid>'),
    (r'<otdoa>1</otdoa>', '<otdoa>0</otdoa>'),
    (r'<ganssext>1</ganssext>', '<ganssext>0</ganssext>'),
    (r'<pref_postech>agps_msb</pref_postech>', '<pref_postech>autogps</pref_postech>'),
    (r'<gsm>1</gsm>', '<gsm>0</gsm>'),
    (r'<wcdma>1</wcdma>', '<wcdma>0</wcdma>'),
    (r'<lte>1</lte>', '<lte>0</lte>'),
    (r'<msisdn>1</msisdn>', '<msisdn>0</msisdn>'),
    (r'<imsi>1</imsi>', '<imsi>0</imsi>'),
    (r'<pref_setid>imsi</pref_setid>', '<pref_setid>ipaddress</pref_setid>'),
]
for pat, rep in subs:
    txt = re.sub(pat, rep, txt)
open(p, "w", encoding="utf-8", newline="\n").write(txt)
PY
    chown 0:0 "${MNT_DIR}/etc/gnss/config/gnss_config_hisi.xml"
    chmod 0644 "${MNT_DIR}/etc/gnss/config/gnss_config_hisi.xml"
    set_xattr "${MNT_DIR}/etc/gnss/config/gnss_config_hisi.xml" "u:object_r:vendor_configs_file:s0"
fi

if [[ -f "${MNT_DIR}/etc/gnss/gnss_lss_thirdparty.conf" ]]; then
    sed -i -E 's/^RMD_DL_(GSM|WCDMA|TD_SCDMA|LTE|CDMA)=true/RMD_DL_\1=false/' \
        "${MNT_DIR}/etc/gnss/gnss_lss_thirdparty.conf"
    chown 0:0 "${MNT_DIR}/etc/gnss/gnss_lss_thirdparty.conf"
    chmod 0644 "${MNT_DIR}/etc/gnss/gnss_lss_thirdparty.conf"
    set_xattr "${MNT_DIR}/etc/gnss/gnss_lss_thirdparty.conf" "u:object_r:vendor_configs_file:s0"
fi

if [[ -f "${MNT_DIR}/bin/hignss_1103" ]]; then
    python3 - "${MNT_DIR}/bin/hignss_1103" <<'PY'
import sys
p = sys.argv[1]
data = bytearray(open(p, "rb").read())
changed = False
# In SETINFO ProcessThreadProc: replace both 10s timed cellular polls (0x2d09e0 simt & 0x2d0fd0 0x1005 roaming)
# `mov w1, #0x2710` (01e28452) with infinite blocking `mov w1, #-1` (01008012) on Wi-Fi-only SCM-W09
for off in (0x2d09e0, 0x2d0fd0):
    if data[off:off+4] == bytes.fromhex("01e28452"):
        data[off:off+4] = bytes.fromhex("01008012")
        changed = True
        print(f"[hignss] Patched 0x{off:x} 10s cellular poll -> blocking sem_wait (-1)")
    elif data[off:off+4] == bytes.fromhex("01008012"):
        print(f"[hignss] 0x{off:x} already patched")
if changed:
    open(p, "wb").write(data)
PY
    chown 0:2000 "${MNT_DIR}/bin/hignss_1103"
    chmod 0755 "${MNT_DIR}/bin/hignss_1103"
    set_xattr "${MNT_DIR}/bin/hignss_1103" "u:object_r:hi110x_daemon_exec:s0"
fi

if [[ -f "${MNT_DIR}/lib64/libprocessgroup.so" ]]; then
    python3 "${SCRIPT_DIR}/patch_libprocessgroup.py" "${MNT_DIR}/lib64/libprocessgroup.so"
    chown 0:0 "${MNT_DIR}/lib64/libprocessgroup.so"
    chmod 0644 "${MNT_DIR}/lib64/libprocessgroup.so"
    set_xattr "${MNT_DIR}/lib64/libprocessgroup.so" "u:object_r:same_process_hal_file:s0"
fi

python3 "${SCRIPT_DIR}/patch_build_props.py" "${MNT_DIR}" "u:object_r:vendor_file:s0"

if [[ "${SELINUX_MODE}" == "enforcing" ]]; then
    echo "==> [5/6] Injecting Enforcing CIL rules, file_contexts, property_contexts, and hwservice_contexts into /vendor/etc/selinux"
    python3 "${SCRIPT_DIR}/patch_vendor_selinux_cil.py" "${MNT_DIR}/etc/selinux"
    chown 0:0 "${MNT_DIR}/etc/selinux/vendor_sepolicy.cil" \
              "${MNT_DIR}/etc/selinux/vendor_file_contexts" \
              "${MNT_DIR}/etc/selinux/vendor_property_contexts"
    chmod 0644 "${MNT_DIR}/etc/selinux/vendor_sepolicy.cil" \
               "${MNT_DIR}/etc/selinux/vendor_file_contexts" \
               "${MNT_DIR}/etc/selinux/vendor_property_contexts"
    set_xattr "${MNT_DIR}/etc/selinux/vendor_sepolicy.cil" "u:object_r:vendor_configs_file:s0"
    set_xattr "${MNT_DIR}/etc/selinux/vendor_file_contexts" "u:object_r:file_contexts_file:s0"
    set_xattr "${MNT_DIR}/etc/selinux/vendor_property_contexts" "u:object_r:vendor_configs_file:s0"
    for ctx_f in \
        "${MNT_DIR}/etc/selinux/vendor_hwservice_contexts" \
        "${MNT_DIR}/etc/selinux/vndservice_contexts"; do
        if [[ -f "${ctx_f}" ]]; then
            chown 0:0 "${ctx_f}"
            chmod 0644 "${ctx_f}"
            set_xattr "${ctx_f}" "u:object_r:vendor_configs_file:s0"
        fi
    done
else
    echo "==> [5/6] Permissive mode: keeping stock /vendor/etc/selinux policy intact"
fi

echo "==> [6/6] Setting SELinux exec domain xattrs on Health HAL binary"
for health_bin in \
    "${MNT_DIR}/bin/hw/android.hardware.health-service.hisi" \
    "${MNT_DIR}/bin/hw/android.hardware.health-service.example"; do
    if [[ -f "${health_bin}" ]]; then
        set_xattr "${health_bin}" "u:object_r:hal_health_default_exec:s0"
        echo "  labeled $(basename "${health_bin}") -> hal_health_default_exec"
    fi
done

if [[ "${SELINUX_MODE}" == "enforcing" ]]; then
    if [[ -f "${MNT_DIR}/bin/powerct" ]]; then
        set_xattr "${MNT_DIR}/bin/powerct" "u:object_r:vendor_powerct_exec:s0"
        echo "  labeled powerct -> vendor_powerct_exec"
    fi

    if [[ "${RELOCATE_GPU_BPF_COMPAT:-0}" == "1" ]]; then
        rm -f "${MNT_DIR}/etc/init/gpu_bpf_compat.rc" "${MNT_DIR}/bin/gpu_bpf_compat"
        echo "  removed legacy vendor gpu_bpf_compat (relocated to /system_ext under bpfloader)"
    fi
fi

sync
umount "${MNT_DIR}"
trap - EXIT
rmdir "${MNT_DIR}"
e2fsck -yf "${OUT_IMG}" || true

echo "SUCCESS: Patched vendor image (${SELINUX_MODE}) written to ${OUT_IMG}"
