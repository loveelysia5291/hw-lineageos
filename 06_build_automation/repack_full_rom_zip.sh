#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Full Recovery-Flashable LineageOS 24 ROM .zip Repacker for Schumann (SCM-W09)
# 1. Replaces boot.img (Permissive default or Enforcing)
# 2. Patches vendor.img with complete Schumann userspace, USB MTP/PTP ConfigFS,
#    authentic DisplayDeviceConfig brightness, and stock HWSCM fingerprint
# 3. Normalizes build.prop fingerprints (WHSCM -> HWSCM, first_api_level=28) across
#    system, system_ext, product, vendor, and odm + OTA metadata for native Play certification
# 4. In Enforcing mode, recompiles neverallow-verified /odm/etc/selinux/precompiled_sepolicy

set -euo pipefail

if [[ "${EUID}" -ne 0 ]]; then
    echo "ERROR: Run with sudo so loop-mounted ext4 UID/GID and SELinux xattrs are preserved." >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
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
MNT_PART=""
cleanup() {
    [[ -n "${MNT_PART}" ]] && umount "${MNT_PART}" 2>/dev/null || true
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

update_op_list_min_size() {
    local part="$1"
    local new_sz="$2"
    if [[ -f "${WORK}/rom/dynamic_partitions_op_list" ]]; then
        python3 "${SCRIPT_DIR}/patch_build_props.py" --update-op-list \
            "${WORK}/rom/dynamic_partitions_op_list" "${part}" "${new_sz}"
    fi
}

patch_ext4_sdat_partition() {
    local part="$1"
    local default_ctx="$2"
    if [[ ! -f "${WORK}/rom/${part}.new.dat.br" || ! -f "${WORK}/rom/${part}.transfer.list" ]]; then
        return 0
    fi

    echo "==> Patching ${part}.new.dat.br (authentic HWSCM fingerprint & properties)"
    brotli -d "${WORK}/rom/${part}.new.dat.br" -o "${WORK}/${part}.new.dat"
    python3 "${SCRIPT_DIR}/sdat_tool.py" sdat2img \
        "${WORK}/rom/${part}.transfer.list" \
        "${WORK}/${part}.new.dat" \
        "${WORK}/${part}_fixed.img"
    rm -f "${WORK}/${part}.new.dat"

    e2fsck -yf "${WORK}/${part}_fixed.img" || true
    if tune2fs -l "${WORK}/${part}_fixed.img" 2>/dev/null | grep -Eq "Filesystem features:.*\bread-only\b"; then
        tune2fs -O ^read-only "${WORK}/${part}_fixed.img" || true
    fi
    if tune2fs -l "${WORK}/${part}_fixed.img" 2>/dev/null | grep -q "shared_blocks"; then
        e2fsck -yf -E unshare_blocks "${WORK}/${part}_fixed.img" || true
    fi

    MNT_PART="${WORK}/mnt_${part}"
    mkdir -p "${MNT_PART}"
    mount -o loop,rw "${WORK}/${part}_fixed.img" "${MNT_PART}" || {
        truncate -s +16M "${WORK}/${part}_fixed.img"
        e2fsck -yf "${WORK}/${part}_fixed.img" || true
        resize2fs "${WORK}/${part}_fixed.img"
        mount -o loop,rw "${WORK}/${part}_fixed.img" "${MNT_PART}"
    }

    if [[ "${part}" == "system_ext" ]]; then
        FREE_SYSEXT_KB="$(df -Pk "${MNT_PART}" | awk 'NR==2 {print $4}')"
        if [[ "${FREE_SYSEXT_KB:-0}" -lt 4096 ]]; then
            umount "${MNT_PART}"
            truncate -s +8M "${WORK}/${part}_fixed.img"
            e2fsck -yf "${WORK}/${part}_fixed.img" || true
            resize2fs "${WORK}/${part}_fixed.img"
            mount -o loop,rw "${WORK}/${part}_fixed.img" "${MNT_PART}"
        fi

        echo "==> Installing open-source Huawei EMUI-style Dolby Atmos & Display Color Mode system app"
        rm -rf "${MNT_PART}/priv-app/AudioFX"
        mkdir -p "${MNT_PART}/priv-app/HuaweiDolbyAtmos" "${MNT_PART}/etc/permissions" "${MNT_PART}/etc/sysconfig"
        if [[ -f "${REPO_ROOT}/out/HuaweiDolbyAtmos.apk" ]]; then
            cp -f "${REPO_ROOT}/out/HuaweiDolbyAtmos.apk" "${MNT_PART}/priv-app/HuaweiDolbyAtmos/HuaweiDolbyAtmos.apk"
        else
            bash "${SCRIPT_DIR}/build_huawei_dolby_apk.sh" "${MNT_PART}/priv-app/HuaweiDolbyAtmos/HuaweiDolbyAtmos.apk"
        fi
        chown 0:0 "${MNT_PART}/priv-app/HuaweiDolbyAtmos" "${MNT_PART}/priv-app/HuaweiDolbyAtmos/HuaweiDolbyAtmos.apk"
        chmod 0755 "${MNT_PART}/priv-app/HuaweiDolbyAtmos"
        chmod 0644 "${MNT_PART}/priv-app/HuaweiDolbyAtmos/HuaweiDolbyAtmos.apk"
        set_xattr "${MNT_PART}/priv-app/HuaweiDolbyAtmos" "u:object_r:system_file:s0"
        set_xattr "${MNT_PART}/priv-app/HuaweiDolbyAtmos/HuaweiDolbyAtmos.apk" "u:object_r:system_file:s0"

        cp -f "${REPO_ROOT}/03_device_huawei_schumann/dolby_atmos/privapp-permissions-schumann-dolby.xml" \
            "${MNT_PART}/etc/permissions/privapp-permissions-schumann-dolby.xml"
        chown 0:0 "${MNT_PART}/etc/permissions/privapp-permissions-schumann-dolby.xml"
        chmod 0644 "${MNT_PART}/etc/permissions/privapp-permissions-schumann-dolby.xml"
        set_xattr "${MNT_PART}/etc/permissions/privapp-permissions-schumann-dolby.xml" "u:object_r:system_file:s0"

        cp -f "${REPO_ROOT}/03_device_huawei_schumann/dolby_atmos/hiddenapi-package-whitelist-schumann-dolby.xml" \
            "${MNT_PART}/etc/sysconfig/hiddenapi-package-whitelist-schumann-dolby.xml"
        chown 0:0 "${MNT_PART}/etc/sysconfig/hiddenapi-package-whitelist-schumann-dolby.xml"
        chmod 0644 "${MNT_PART}/etc/sysconfig/hiddenapi-package-whitelist-schumann-dolby.xml"
        set_xattr "${MNT_PART}/etc/sysconfig/hiddenapi-package-whitelist-schumann-dolby.xml" "u:object_r:system_file:s0"
    fi

    if [[ "${part}" == "system_ext" && "${KERNEL_SELINUX_MODE}" == "enforcing" ]]; then

        echo "==> Installing freestanding /system_ext/bin/gpu_bpf_compat (bpfloader domain)"
        mkdir -p "${MNT_PART}/bin" "${MNT_PART}/etc/init"
        bash "${SCRIPT_DIR}/build_gpu_bpf_compat.sh" "${MNT_PART}/bin/gpu_bpf_compat"
        chown 0:2000 "${MNT_PART}/bin/gpu_bpf_compat"
        chmod 0755 "${MNT_PART}/bin/gpu_bpf_compat"
        set_xattr "${MNT_PART}/bin/gpu_bpf_compat" "u:object_r:bpfloader_exec:s0"

        cat > "${MNT_PART}/etc/init/gpu_bpf_compat.rc" <<'RC'
on property:bpf.progs_loaded=1
    exec -- /system_ext/bin/gpu_bpf_compat
RC
        chown 0:0 "${MNT_PART}/etc/init/gpu_bpf_compat.rc"
        chmod 0644 "${MNT_PART}/etc/init/gpu_bpf_compat.rc"
        set_xattr "${MNT_PART}/etc/init/gpu_bpf_compat.rc" "u:object_r:system_file:s0"

        SEXT_FC="${MNT_PART}/etc/selinux/system_ext_file_contexts"
        if [[ -f "${SEXT_FC}" ]] && ! grep -q "gpu_bpf_compat" "${SEXT_FC}"; then
            printf "\n/(system_ext|system/system_ext)/bin/gpu_bpf_compat  u:object_r:bpfloader_exec:s0\n" >> "${SEXT_FC}"
            chown 0:0 "${SEXT_FC}"
            chmod 0644 "${SEXT_FC}"
            set_xattr "${SEXT_FC}" "u:object_r:file_contexts_file:s0"
        fi

        if [[ -s "${WORK}/vendor_relocated.prop" && -f "${MNT_PART}/etc/build.prop" ]]; then
            python3 - "${MNT_PART}/etc/build.prop" "${WORK}/vendor_relocated.prop" <<'PY'
import sys
dst_path, src_path = sys.argv[1], sys.argv[2]
dst_lines = [l.rstrip("\r\n") for l in open(dst_path, "r", encoding="utf-8", errors="surrogateescape")]
reloc = {}
for l in open(src_path, "r", encoding="utf-8"):
    s = l.rstrip("\r\n")
    if "=" in s and not s.lstrip().startswith("#"):
        k, v = s.split("=", 1)
        reloc[k] = v
out = []
seen = set()
for s in dst_lines:
    if "=" in s and not s.lstrip().startswith("#"):
        k = s.split("=", 1)[0]
        if k in reloc:
            out.append(f"{k}={reloc[k]}")
            seen.add(k)
            continue
    out.append(s)
for k, v in reloc.items():
    if k not in seen:
        out.append(f"{k}={v}")
with open(dst_path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fp:
    fp.write("\n".join(out) + "\n")
PY
            chown 0:0 "${MNT_PART}/etc/build.prop"
            chmod 0644 "${MNT_PART}/etc/build.prop"
            set_xattr "${MNT_PART}/etc/build.prop" "u:object_r:system_file:s0"
        fi
    fi

    if [[ "${part}" == "odm" ]]; then
        DOLBY_RC="${MNT_PART}/etc/init/vendor.huawei.hardware.dolby.dms@1.0-service.rc"
        if [[ -f "${DOLBY_RC}" ]]; then
            sed -i 's|mkdir data/vendor/media|mkdir /data/vendor/media|' "${DOLBY_RC}"
            if ! grep -q "restorecon_recursive /data/vendor/media" "${DOLBY_RC}"; then
                sed -i '/mkdir \/data\/vendor\/media/a\    restorecon_recursive /data/vendor/media' "${DOLBY_RC}"
            fi
            chown 0:0 "${DOLBY_RC}"
            chmod 0644 "${DOLBY_RC}"
            set_xattr "${DOLBY_RC}" "u:object_r:vendor_configs_file:s0"
        fi
        if [[ -f "${MNT_PART}/lib64/libdlbdsservice.so" ]]; then
            python3 "${SCRIPT_DIR}/patch_libdlbdsservice.py" "${MNT_PART}/lib64/libdlbdsservice.so"
            chown 0:0 "${MNT_PART}/lib64/libdlbdsservice.so"
            chmod 0644 "${MNT_PART}/lib64/libdlbdsservice.so"
            set_xattr "${MNT_PART}/lib64/libdlbdsservice.so" "u:object_r:vendor_file:s0"
        fi
        if [[ -f "${MNT_PART}/etc/build.prop" ]]; then
            if grep -q "^ro\.odm\.config\.dolby_dap=" "${MNT_PART}/etc/build.prop"; then
                sed -i 's/^ro\.odm\.config\.dolby_dap=.*/ro.odm.config.dolby_dap=true/' "${MNT_PART}/etc/build.prop"
            else
                printf "\nro.odm.config.dolby_dap=true\n" >> "${MNT_PART}/etc/build.prop"
            fi
            chown 0:0 "${MNT_PART}/etc/build.prop"
            chmod 0644 "${MNT_PART}/etc/build.prop"
            set_xattr "${MNT_PART}/etc/build.prop" "u:object_r:vendor_file:s0"
        fi
        MIXER_PATHS_XML="${MNT_PART}/etc/audio/hi6405/mixer_paths_SCM.xml"
        if [[ -f "${MIXER_PATHS_XML}" ]]; then
            echo "==> Upgrading VoIP communication-speaker* paths in mixer_paths_SCM.xml from 2PA to 4PA (matching EMUI 11)"
            python3 - "${MIXER_PATHS_XML}" <<'PY'
import re, sys
path = sys.argv[1]
txt = open(path, "r", encoding="utf-8", errors="surrogateescape").read()
def upgrade_block(src, block_name, old_ref, new_ref):
    pat = re.compile(rf'(<path\s+name="{re.escape(block_name)}"\s*>.*?</path>)', re.DOTALL)
    return pat.sub(lambda m: m.group(1).replace(old_ref, new_ref), src, count=1)
txt = upgrade_block(txt, "communication-speaker", '<path name="audio-2pa-play" />', '<path name="audio-4pa-play" />')
txt = upgrade_block(txt, "communication-speaker-earpiece", '<path name="force-speaker-2pa" />', '<path name="force-speaker-4pa" />')
txt = upgrade_block(txt, "communication-speaker-headset", '<path name="force-speaker-2pa" />', '<path name="force-speaker-4pa" />')
with open(path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fp:
    fp.write(txt)
PY
            chown 0:0 "${MIXER_PATHS_XML}"
            chmod 0644 "${MIXER_PATHS_XML}"
            set_xattr "${MIXER_PATHS_XML}" "u:object_r:vendor_configs_file:s0"
        fi
    fi

    if [[ "${part}" == "odm" && "${KERNEL_SELINUX_MODE}" == "enforcing" ]]; then
        FREE_ODM_KB="$(df -Pk "${MNT_PART}" | awk 'NR==2 {print $4}')"
        if [[ "${FREE_ODM_KB:-0}" -lt 2048 ]]; then
            umount "${MNT_PART}"
            truncate -s +8M "${WORK}/${part}_fixed.img"
            e2fsck -yf "${WORK}/${part}_fixed.img" || true
            resize2fs "${WORK}/${part}_fixed.img"
            mount -o loop,rw "${WORK}/${part}_fixed.img" "${MNT_PART}"
        fi

        MNT_VEND="${WORK}/mnt_vendor"
        mkdir -p "${MNT_VEND}"
        mount -o loop,ro "${WORK}/vendor_fixed.img" "${MNT_VEND}"

        python3 "${SCRIPT_DIR}/compile_split_sepolicy.py" \
            "${WORK}/rom" \
            "${MNT_VEND}/etc/selinux" \
            "${MNT_PART}/etc/selinux"

        chown 0:0 "${MNT_PART}/etc/selinux/precompiled_sepolicy"
        chmod 0644 "${MNT_PART}/etc/selinux/precompiled_sepolicy"
        set_xattr "${MNT_PART}/etc/selinux/precompiled_sepolicy" "u:object_r:sepolicy_file:s0"
        for sha_f in "${MNT_PART}"/etc/selinux/precompiled_sepolicy.*.sha256; do
            if [[ -f "${sha_f}" ]]; then
                chown 0:0 "${sha_f}"
                chmod 0644 "${sha_f}"
                set_xattr "${sha_f}" "u:object_r:vendor_configs_file:s0"
            fi
        done

        umount "${MNT_VEND}"
        MNT_VEND=""
    fi

    python3 "${SCRIPT_DIR}/patch_build_props.py" "${MNT_PART}" "${default_ctx}"

    if [[ "${part}" == "system" ]]; then
        SYS_LIB64=""
        if [[ -f "${MNT_PART}/lib64/libaudiohal.so" ]]; then
            SYS_LIB64="${MNT_PART}/lib64"
        elif [[ -f "${MNT_PART}/system/lib64/libaudiohal.so" ]]; then
            SYS_LIB64="${MNT_PART}/system/lib64"
        fi
        PREGAIN_SO="${REPO_ROOT}/03_device_huawei_schumann/dolby_atmos/af_pregain/libaudiohal.so"
        if [[ -n "${SYS_LIB64}" && -f "${PREGAIN_SO}" ]]; then
            FREE_SYS_KB="$(df -Pk "${MNT_PART}" | awk 'NR==2 {print $4}')"
            if [[ "${FREE_SYS_KB:-0}" -lt 2048 ]]; then
                umount "${MNT_PART}"
                truncate -s +8M "${WORK}/${part}_fixed.img"
                e2fsck -yf "${WORK}/${part}_fixed.img" || true
                resize2fs "${WORK}/${part}_fixed.img"
                mount -o loop,rw "${WORK}/${part}_fixed.img" "${MNT_PART}"
            fi
            echo "==> Installing stock EffectDapController pregain/bypass wrapper into ${SYS_LIB64}/libaudiohal.so"
            if [[ ! -f "${SYS_LIB64}/libaudiohal_stock.so" ]]; then
                mv -f "${SYS_LIB64}/libaudiohal.so" "${SYS_LIB64}/libaudiohal_stock.so"
            fi
            chown 0:0 "${SYS_LIB64}/libaudiohal_stock.so"
            chmod 0644 "${SYS_LIB64}/libaudiohal_stock.so"
            set_xattr "${SYS_LIB64}/libaudiohal_stock.so" "u:object_r:system_lib_file:s0"

            cp -f "${PREGAIN_SO}" "${SYS_LIB64}/libaudiohal.so"
            chown 0:0 "${SYS_LIB64}/libaudiohal.so"
            chmod 0644 "${SYS_LIB64}/libaudiohal.so"
            set_xattr "${SYS_LIB64}/libaudiohal.so" "u:object_r:system_lib_file:s0"
        fi
        SYS_PG_SO=""
        if [[ -f "${MNT_PART}/lib64/libprocessgroup.so" ]]; then
            SYS_PG_SO="${MNT_PART}/lib64/libprocessgroup.so"
        elif [[ -f "${MNT_PART}/system/lib64/libprocessgroup.so" ]]; then
            SYS_PG_SO="${MNT_PART}/system/lib64/libprocessgroup.so"
        fi
        if [[ -n "${SYS_PG_SO}" ]]; then
            echo "==> Patching ${SYS_PG_SO} to avoid isolated-UID EBUSY cgroup spinloop"
            python3 "${SCRIPT_DIR}/patch_libprocessgroup.py" "${SYS_PG_SO}"
            chown 0:0 "${SYS_PG_SO}"
            chmod 0644 "${SYS_PG_SO}"
            set_xattr "${SYS_PG_SO}" "u:object_r:system_lib_file:s0"
        fi
        SYS_TP=""
        if [[ -f "${MNT_PART}/etc/task_profiles.json" ]]; then
            SYS_TP="${MNT_PART}/etc/task_profiles.json"
        elif [[ -f "${MNT_PART}/system/etc/task_profiles.json" ]]; then
            SYS_TP="${MNT_PART}/system/etc/task_profiles.json"
        fi
        if [[ -n "${SYS_TP}" ]]; then
            echo "==> Promoting SFMainPolicy & SFRenderEnginePolicy out of system-background (0-3) into top-app (0-7)"
            python3 - "${SYS_TP}" <<'PY'
import json, sys
p = sys.argv[1]
with open(p, "r", encoding="utf-8") as fp:
    data = json.load(fp)
changed = 0
for prof in data.get("Profiles", []):
    if prof.get("Name") in ("SFMainPolicy", "SFRenderEnginePolicy"):
        for act in prof.get("Actions", []):
            params = act.get("Params", {})
            if params.get("Controller") == "cpuset" and params.get("Path") == "system-background":
                params["Path"] = "top-app"
                changed += 1
if changed:
    with open(p, "w", encoding="utf-8", newline="\n") as fp:
        json.dump(data, fp, indent=2)
        fp.write("\n")
    print(f"[task_profiles] Updated {changed} SurfaceFlinger cpuset actions -> top-app")
PY
            chown 0:0 "${SYS_TP}"
            chmod 0644 "${SYS_TP}"
            set_xattr "${SYS_TP}" "u:object_r:system_file:s0"
        fi
        SYS_BP=""
        if [[ -f "${MNT_PART}/build.prop" ]]; then
            SYS_BP="${MNT_PART}/build.prop"
        elif [[ -f "${MNT_PART}/system/build.prop" ]]; then
            SYS_BP="${MNT_PART}/system/build.prop"
        fi
        if [[ -n "${SYS_BP}" ]]; then
            SYS_BP_CHANGED=0
            if grep -q "^dalvik\.vm\.usap_pool_enabled=false" "${SYS_BP}"; then
                echo "==> Enabling ART USAP Zygote pre-fork pool in ${SYS_BP} for faster cold app launches"
                sed -i 's/^dalvik\.vm\.usap_pool_enabled=false/dalvik.vm.usap_pool_enabled=true/' "${SYS_BP}"
                SYS_BP_CHANGED=1
            fi
            if grep -q "^dalvik\.vm\.usap_pool_size_max=" "${SYS_BP}"; then
                echo "==> Limiting ART USAP standby pool max to 1 worker in ${SYS_BP} (~14 MiB saved)"
                sed -i 's/^dalvik\.vm\.usap_pool_size_max=.*/dalvik.vm.usap_pool_size_max=1/' "${SYS_BP}"
                SYS_BP_CHANGED=1
            fi
            if [[ "${SYS_BP_CHANGED}" -eq 1 ]]; then
                chown 0:0 "${SYS_BP}"
                chmod 0644 "${SYS_BP}"
                set_xattr "${SYS_BP}" "u:object_r:system_file:s0"
            fi
        fi
    fi

    if [[ "${part}" == "system" && -f "${MNT_PART}/etc/security/otacerts.zip" && -f "${REPO_ROOT}/06_build_automation/keys/lineage_schumann_ota.x509.pem" ]]; then
        echo "==> Replacing testkey.x509.pem inside /system/etc/security/otacerts.zip with lineage_schumann_ota.x509.pem"
        python3 - "${MNT_PART}/etc/security/otacerts.zip" "${REPO_ROOT}/06_build_automation/keys/lineage_schumann_ota.x509.pem" <<'PY'
import sys, zipfile
zip_path, cert_path = sys.argv[1], sys.argv[2]
cert_data = open(cert_path, "rb").read()
with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zi = zipfile.ZipInfo("lineage_schumann_ota.x509.pem", date_time=(2008, 1, 1, 0, 0, 0))
    zi.external_attr = 0o100644 << 16
    zf.writestr(zi, cert_data)
PY
        chown 0:0 "${MNT_PART}/etc/security/otacerts.zip"
        chmod 0644 "${MNT_PART}/etc/security/otacerts.zip"
        set_xattr "${MNT_PART}/etc/security/otacerts.zip" "u:object_r:system_file:s0"
    fi

    sync
    umount "${MNT_PART}"
    MNT_PART=""
    e2fsck -yf "${WORK}/${part}_fixed.img" || true

    NEW_PART_SIZE="$(stat -c%s "${WORK}/${part}_fixed.img")"
    update_op_list_min_size "${part}" "${NEW_PART_SIZE}"

    mkdir -p "${WORK}/sdat_${part}"
    python3 "${SCRIPT_DIR}/sdat_tool.py" img2sdat \
        "${WORK}/${part}_fixed.img" \
        "${WORK}/sdat_${part}" \
        --prefix "${part}"
    rm -f "${WORK}/${part}_fixed.img"

    brotli -q 6 -f "${WORK}/sdat_${part}/${part}.new.dat" -o "${WORK}/rom/${part}.new.dat.br"
    cp -f "${WORK}/sdat_${part}/${part}.transfer.list" "${WORK}/rom/${part}.transfer.list"
    cp -f "${WORK}/sdat_${part}/${part}.patch.dat" "${WORK}/rom/${part}.patch.dat"
    rm -rf "${WORK}/sdat_${part}"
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

    RELOCATE_GPU_BPF_COMPAT=1 VENDOR_RELOCATED_PROPS_OUT="${WORK}/vendor_relocated.prop" \
    bash "${SCRIPT_DIR}/patch_vendor_image.sh" \
        "${WORK}/vendor_raw.img" \
        "${WORK}/vendor_fixed.img"
    rm -f "${WORK}/vendor_raw.img"

    echo "==> [4/6] Normalizing stock HWSCM props & split SELinux across system_ext, odm, product & system"
    patch_ext4_sdat_partition "system_ext" "u:object_r:system_file:s0"
    patch_ext4_sdat_partition "odm" "u:object_r:vendor_file:s0"
    patch_ext4_sdat_partition "product" "u:object_r:system_file:s0"
    patch_ext4_sdat_partition "system" "u:object_r:system_file:s0"

    echo "==> [5/6] Compressing patched vendor_fixed.img -> vendor.new.dat.br"
    NEW_VENDOR_SIZE="$(stat -c%s "${WORK}/vendor_fixed.img")"
    update_op_list_min_size "vendor" "${NEW_VENDOR_SIZE}"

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

echo "==> [6/6] Updating OTA metadata, preparing dual-cert recovery otacerts & whole-file OTA signing -> ${OUT_ZIP_ABS}"
python3 "${SCRIPT_DIR}/patch_build_props.py" --ota-dir "${WORK}/rom"
python3 "${SCRIPT_DIR}/sign_ota_zip.py" --prepare-rom-dir "${WORK}/rom"
rm -f "${OUT_ZIP_ABS}"
(
    cd "${WORK}/rom"
    zip -qry -1 -n .br:.new.dat:.img "${OUT_ZIP_ABS}" .
)
python3 "${SCRIPT_DIR}/sign_ota_zip.py" --sign-zip "${OUT_ZIP_ABS}"

echo "SUCCESS: Signed flashable fixed ROM zip created at ${OUT_ZIP_ABS}"
