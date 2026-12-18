#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Complete SELinux Enforcing CIL & Contexts Patcher for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)
Targets LineageOS 24 / Android 17 split sepolicy (`/vendor/etc/selinux/*`).

Why switching to SELinux Enforcing previously broke boot & hardware on Schumann:
1. `/odm/etc/selinux/precompiled_sepolicy` overrode `/vendor/etc/selinux/vendor_sepolicy.cil`
   at boot unless recompiled with `secilc`.
2. Upstream `device/huawei/compat/sepolicy/common/vendor/*.te` contained 4-line stub domains
   (`oeminfo_nvm` [marked `critical`!], `hi110x_daemon`, `vendor_hisi_init`, `hal_bsoh_default`,
   `hal_drm_widevine`, `hal_hiaiserver_default`, `hal_jpegdec_default`, `hal_libteec_default`,
   `hal_motion_default`, `hal_touchscreen_default`, `hal_vdecoder_default`) and ~45 custom
   device/data types (`teecd_device`, `oeminfo_nvm_block_device`, `imw_device`, `hi110x_dev`,
   `nve_block_device`, `cambuf_device`, `ivp_device`, `wifi_vendor_data_file`, etc.) with ZERO
   `allow` rules.
3. Three vendor executables invoked by `init` (`android.hardware.health-service.hisi`,
   `powerct`, `gpu_bpf_compat`) had `u:object_r:vendor_file:s0` with no domain transition,
   causing `init` to refuse to start them in Enforcing mode.
4. `teecd_data_file` (`/sec_storage`) was mistakenly placed in `core_data_file_type`, and
   `splash_data_file`, `teecd_data_file`, `hisee_data_file` lacked `contextmount_type`, causing
   `fstab.kirin980` `context=` mounts to fail `filesystem { relabelto }` in Enforcing mode.
5. Upstream `vendor_sepolicy.cil` used regex metacharacters (`.*`, `(/.*)?`, `[0-9]`) inside
   `genfscon` paths, whereas Linux kernel `security_genfs_sid()` performs literal directory-prefix
   `strncmp` matching only.
"""
import os
import re
import sys

BEGIN_MARKER = ";; BEGIN_SCHUMANN_ENFORCING_FIXES"
END_MARKER = ";; END_SCHUMANN_ENFORCING_FIXES"


def build_enforcing_cil(vers: str, existing_cil: str) -> str:
    v = f"_{vers}"

    # Helper macros producing clean CIL rules
    R_DIR = "(ioctl read getattr lock open watch watch_reads search)"
    RW_DIR = "(ioctl read write getattr lock open watch watch_reads add_name remove_name search)"
    CREATE_DIR = "(ioctl read write create getattr setattr lock rename open watch watch_reads add_name remove_name reparent search rmdir)"
    R_FILE = "(ioctl read getattr lock map open watch watch_reads)"
    R_PROP = "(read getattr map open)"
    W_FILE = "(ioctl write getattr lock append map open)"
    RW_FILE = "(ioctl read write getattr lock append map open watch watch_reads)"
    CREATE_FILE = "(ioctl read write create getattr setattr lock append map unlink rename open watch watch_reads)"
    RX_FILE = "(ioctl read getattr lock map execute open watch watch_reads execute_no_trans)"
    R_LNK = "(ioctl read getattr lock map open watch watch_reads)"
    CREATE_LNK = "(ioctl read write create getattr setattr lock append map unlink rename open watch watch_reads)"
    CREATE_SOCK = "(ioctl read write create getattr setattr lock append map unlink link rename open watch watch_reads)"
    STREAM_SOCK_PERMS = "(ioctl read write create getattr setattr lock append map bind connect listen accept getopt setopt shutdown connectto)"
    DGRAM_SOCK_PERMS = "(ioctl read write create getattr setattr lock append map bind connect getopt setopt shutdown sendto)"
    NETLINK_SOCK_PERMS = "(read write create getattr setattr lock append map bind connect getopt setopt shutdown)"

    lines = [
        BEGIN_MARKER,
        f";; Auto-generated for platform sepolicy version {vers} (Schumann SCM-W09 Enforcing)",
        "",
        ";; ============================================================================",
        ";; 1. Custom Types & Attribute Memberships",
        ";; ============================================================================",
    ]

    new_types = [
        # Missing Kirin 980 / Schumann sysfs, device, property, and service domain types
        ("sysfs_fingerprint", ["fs_type", "sysfs_type"]),
        ("sysfs_hi110x", ["fs_type", "sysfs_type"]),
        ("sysfs_hisi_vibrator", ["fs_type", "sysfs_type"]),
        ("sysfs_hisi_backlight", ["fs_type", "sysfs_type"]),
        ("smartpakit_device", ["dev_type"]),
        ("ipu_device", ["dev_type"]),
        ("hwlog_device", ["dev_type"]),
        ("vendor_fp_log_file", ["file_type", "data_file_type"]),
        ("hiai_vendor_data_file", ["file_type", "data_file_type"]),
        ("vendor_hisi_prop", ["property_type", "vendor_property_type", "vendor_public_property_type"]),
        ("vendor_powerct", ["domain"]),
        ("vendor_powerct_exec", ["file_type", "exec_type", "vendor_file_type"]),
        ("vendor_gpu_bpf_compat", ["domain", "bpfdomain"]),
        ("vendor_gpu_bpf_compat_exec", ["file_type", "exec_type", "vendor_file_type"]),
    ]

    for tname, tattrs in new_types:
        if not re.search(rf"^\(type\s+{re.escape(tname)}\)", existing_cil, flags=re.M):
            lines.append(f"(type {tname})")
            lines.append(f"(roletype object_r {tname})")
        for a in tattrs:
            lines.append(f"(typeattributeset {a} ({tname}))")

    lines += [
        "(roletype r vendor_powerct)",
        "(roletype r vendor_gpu_bpf_compat)",
        "",
        ";; Fix Widevine DRM HAL missing hal_drm_server attributes",
        "(typeattributeset halserverdomain (hal_drm_widevine))",
        "(typeattributeset hal_drm (hal_drm_widevine))",
        "(typeattributeset hal_drm_server (hal_drm_widevine))",
        "",
        ";; Register HAL client domain memberships (exact expansion of AOSP hal_client_domain macro)",
        f"(typeattributeset halclientdomain (system_app{v} system_server{v} hal_camera_default hal_fingerprint_default hal_drm_widevine hal_face_default hal_keymaster_default hal_gatekeeper_default hal_sensors_default mediacodec))",
        f"(typeattributeset hal_audio_client (system_app{v}))",
        "(typeattributeset hal_power_client (hal_fingerprint_default))",
        "(typeattributeset hal_graphics_composer_client (hal_camera_default))",
        f"(typeattributeset hal_hiaiserver_client (system_server{v} hal_camera_default mediacodec))",
        f"(typeattributeset hal_jpegdec_client (system_server{v} hal_camera_default mediacodec))",
        f"(typeattributeset hal_vdecoder_client (system_server{v} hal_camera_default mediacodec))",
        f"(typeattributeset hal_libteec_client (system_server{v} hal_camera_default hal_fingerprint_default hal_drm_widevine hal_face_default hal_keymaster_default hal_gatekeeper_default))",
        f"(typeattributeset hal_motion_client (system_server{v} hal_sensors_default))",
        f"(typeattributeset hal_touchscreen_client (system_server{v} hal_fingerprint_default))",
        "",
        ";; Missing bidirectional HwBinder IPC rules on upstream Huawei stub HAL attributes",
        ";; (Required by Keymaster -> hal_libteec_default during FBE /data installkey before bootanimation!)",
        "(allow hal_libteec_client hal_libteec_server (binder (call transfer)))",
        "(allow hal_libteec_server hal_libteec_client (binder (call transfer)))",
        "(allow hal_libteec_client hal_libteec_server (fd (use)))",
        "(allow hal_libteec_server hal_libteec_client (fd (use)))",
        "(allow hal_hiaiserver_client hal_hiaiserver_server (binder (call transfer)))",
        "(allow hal_hiaiserver_server hal_hiaiserver_client (binder (call transfer)))",
        "(allow hal_hiaiserver_client hal_hiaiserver_server (fd (use)))",
        "(allow hal_hiaiserver_server hal_hiaiserver_client (fd (use)))",
        "(allow hal_jpegdec_client hal_jpegdec_server (binder (call transfer)))",
        "(allow hal_jpegdec_server hal_jpegdec_client (binder (call transfer)))",
        "(allow hal_jpegdec_client hal_jpegdec_server (fd (use)))",
        "(allow hal_jpegdec_server hal_jpegdec_client (fd (use)))",
        "(allow hal_vdecoder_client hal_vdecoder_server (binder (call transfer)))",
        "(allow hal_vdecoder_server hal_vdecoder_client (binder (call transfer)))",
        "(allow hal_vdecoder_client hal_vdecoder_server (fd (use)))",
        "(allow hal_vdecoder_server hal_vdecoder_client (fd (use)))",
        "(allow hal_motion_client hal_motion_server (binder (call transfer)))",
        "(allow hal_motion_server hal_motion_client (binder (call transfer)))",
        "(allow hal_motion_client hal_motion_server (fd (use)))",
        "(allow hal_motion_server hal_motion_client (fd (use)))",
        "(allow hal_touchscreen_client hal_touchscreen_server (binder (call transfer)))",
        "(allow hal_touchscreen_server hal_touchscreen_client (binder (call transfer)))",
        "(allow hal_touchscreen_client hal_touchscreen_server (fd (use)))",
        "(allow hal_touchscreen_server hal_touchscreen_client (fd (use)))",
        "",
        ";; ============================================================================",
        ";; 2. Domain Transitions for vendor_powerct & vendor_gpu_bpf_compat",
        ";; ============================================================================",
    ]

    for dom, exec_t in [
        ("vendor_powerct", "vendor_powerct_exec"),
        ("vendor_gpu_bpf_compat", "vendor_gpu_bpf_compat_exec"),
    ]:
        lines += [
            f"(allow init{v} {exec_t} (file (read getattr map execute open)))",
            f"(allow init{v} {dom} (process (transition siginh rlimitinh)))",
            f"(allow {dom} {exec_t} (file (read getattr map execute open entrypoint)))",
            f"(dontaudit init{v} {dom} (process (noatsecure)))",
            f"(typetransition init{v} {exec_t} process {dom})",
        ]

    lines += [
        "",
        ";; vendor_gpu_bpf_compat: transitions cleanly from init; bpffs write is restricted to bpfloader in A17",
        "(allow vendor_gpu_bpf_compat self (bpf (map_create map_read map_write)))",
        f"(dontaudit vendor_gpu_bpf_compat fs_bpf{v} (dir (search write add_name getattr open)))",
        f"(dontaudit vendor_gpu_bpf_compat fs_bpf{v} (file (create write setattr open read getattr)))",
        f"(allow gpuservice{v} vendor_gpu_bpf_compat (bpf (map_read map_write)))",
        "",
        ";; vendor_powerct: battery/charger anti-counterfeit & runtime message daemon",
        f"(allow vendor_powerct vendor_configs_file{v} (dir {R_DIR}))",
        f"(allow vendor_powerct vendor_configs_file{v} (file {R_FILE}))",
        f"(allow vendor_powerct sysfs_power (dir {R_DIR}))",
        f"(allow vendor_powerct sysfs_power (file {RW_FILE}))",
        f"(allow vendor_powerct sysfs_power (lnk_file {R_LNK}))",
        f"(allow vendor_powerct splash_data_file (dir {CREATE_DIR}))",
        f"(allow vendor_powerct splash_data_file (file {CREATE_FILE}))",
        f"(allow vendor_powerct oeminfo_nvm_socket (sock_file {W_FILE}))",
        "(allow vendor_powerct oeminfo_nvm (unix_stream_socket (connectto)))",
        f"(allow vendor_powerct self (netlink_socket {NETLINK_SOCK_PERMS}))",
        f"(allow vendor_powerct self (netlink_generic_socket {NETLINK_SOCK_PERMS}))",
        f"(allow vendor_powerct self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        "",
        ";; ============================================================================",
        ";; 3. Critical Boot Daemons: oeminfo_nvm, tee (teecd), vendor_hisi_init, kernel",
        ";; ============================================================================",
        ";; oeminfo_nvm_server (marked `critical` in init.schumann.rc!)",
        "(allow oeminfo_nvm self (capability (chown fowner fsetid sys_nice)))",
        "(allow oeminfo_nvm self (cap_userns (chown fowner fsetid sys_nice)))",
        f"(allow oeminfo_nvm block_device{v} (dir {R_DIR}))",
        f"(allow oeminfo_nvm oeminfo_nvm_block_device (blk_file {RW_FILE}))",
        f"(allow oeminfo_nvm oeminfo_nvm_device (dir {R_DIR}))",
        f"(allow oeminfo_nvm oeminfo_nvm_device (chr_file {RW_FILE}))",
        f"(allow oeminfo_nvm nve_block_device (blk_file {RW_FILE}))",
        f"(allow oeminfo_nvm nve_block_device (chr_file {RW_FILE}))",
        f"(allow oeminfo_nvm socket_device{v} (dir {RW_DIR}))",
        f"(typetransition oeminfo_nvm socket_device{v} sock_file oeminfo_nvm_socket)",
        f"(allow oeminfo_nvm oeminfo_nvm_socket (sock_file {CREATE_SOCK}))",
        f"(allow oeminfo_nvm hisecd_socket (sock_file {CREATE_SOCK}))",
        f"(allow oeminfo_nvm hisee_data_file (dir {CREATE_DIR}))",
        f"(allow oeminfo_nvm hisee_data_file (file {CREATE_FILE}))",
        f"(allow oeminfo_nvm splash_data_file (dir {CREATE_DIR}))",
        f"(allow oeminfo_nvm splash_data_file (file {CREATE_FILE}))",
        f"(allow oeminfo_nvm sysfs_hisee (dir {R_DIR}))",
        f"(allow oeminfo_nvm sysfs_hisee (file {RW_FILE}))",
        f"(allow oeminfo_nvm sysfs_hisee (lnk_file {R_LNK}))",
        f"(allow oeminfo_nvm sysfs{v} (dir {R_DIR}))",
        f"(allow oeminfo_nvm sysfs{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm sysfs{v} (lnk_file {R_LNK}))",
        f"(allow oeminfo_nvm sysfs_block{v} (dir {R_DIR}))",
        f"(allow oeminfo_nvm sysfs_block{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm sysfs_block{v} (lnk_file (read getattr)))",
        f"(allow oeminfo_nvm sysfs_devices_block{v} (dir {R_DIR}))",
        f"(allow oeminfo_nvm sysfs_devices_block{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm sysfs_devices_block{v} (lnk_file (read getattr)))",
        f"(allow oeminfo_nvm sysfs_devices_system_cpu{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm proc_cmdline{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm proc{v} (file {R_FILE}))",
        f"(allow oeminfo_nvm proc{v} (lnk_file (read getattr)))",
        f"(allow oeminfo_nvm teecd_device (chr_file {RW_FILE}))",
        f"(allow oeminfo_nvm tee{v} (fd (use)))",
        f"(allow oeminfo_nvm tee{v} (unix_stream_socket (connectto)))",
        f"(allow oeminfo_nvm hwlog_device (chr_file {RW_FILE}))",
        f"(allow oeminfo_nvm pmsg_device{v} (chr_file {W_FILE}))",
        f"(allow oeminfo_nvm self (unix_stream_socket {STREAM_SOCK_PERMS}))",
        f"(allow oeminfo_nvm self (netlink_socket {NETLINK_SOCK_PERMS}))",
        f"(allow oeminfo_nvm self (netlink_generic_socket {NETLINK_SOCK_PERMS}))",
        f"(allow oeminfo_nvm self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        "",
        ";; teecd (tee) & hal_libteec_default & TEE hardware clients (Keymaster, Gatekeeper, Fingerprint, Widevine, Face)",
        f"(allow tee{v} self (capability (chown fowner fsetid dac_override dac_read_search sys_rawio)))",
        f"(allow tee{v} self (cap_userns (chown fowner fsetid dac_override dac_read_search sys_rawio)))",
        f"(allow tee{v} block_device{v} (dir {R_DIR}))",
        f"(allow tee{v} teecd_blkdev (blk_file {RW_FILE}))",
        f"(allow tee{v} teecd_device (chr_file {RW_FILE}))",
        f"(allow tee{v} teecd_data_file (dir {CREATE_DIR}))",
        f"(allow tee{v} teecd_data_file (file {CREATE_FILE}))",
        f"(allow tee{v} teecd_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow tee{v} teecd_vendor_data_file (file {CREATE_FILE}))",
        f"(allow tee{v} hisee_data_file (dir {CREATE_DIR}))",
        f"(allow tee{v} hisee_data_file (file {CREATE_FILE}))",
        f"(allow tee{v} splash_data_file (dir {CREATE_DIR}))",
        f"(allow tee{v} splash_data_file (file {CREATE_FILE}))",
        f"(allow tee{v} data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow tee{v} data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow tee{v} oeminfo_nvm_socket (sock_file {W_FILE}))",
        f"(allow tee{v} oeminfo_nvm (unix_stream_socket (connectto)))",
        f"(allow tee{v} hwlog_device (chr_file {RW_FILE}))",
        "",
        f"(allow hal_libteec_default hwservicemanager{v} (binder (call transfer)))",
        f"(allow hwservicemanager{v} hal_libteec_default (binder (call transfer)))",
        f"(allow hal_libteec_default hwservicemanager_prop{v} (file {R_PROP}))",
        f"(allow hal_libteec_default hidl_base_hwservice{v} (hwservice_manager (add)))",
        f"(allow hal_libteec_default teecd_device (chr_file {RW_FILE}))",
        f"(allow hal_libteec_default tee{v} (fd (use)))",
        f"(allow hal_libteec_default tee{v} (unix_stream_socket (connectto)))",
        f"(allow hal_libteec_default teecd_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow hal_libteec_default teecd_vendor_data_file (file {CREATE_FILE}))",
        f"(allow hal_libteec_default ion_device{v} (chr_file {RW_FILE}))",
    ]

    for tee_client in [
        "hal_keymaster_default",
        "hal_gatekeeper_default",
        "hal_fingerprint_default",
        "hal_drm_widevine",
        "hal_face_default",
        "hal_camera_default",
    ]:
        lines += [
            f"(allow {tee_client} teecd_device (chr_file {RW_FILE}))",
            f"(allow {tee_client} tee{v} (fd (use)))",
            f"(allow {tee_client} tee{v} (unix_stream_socket (connectto)))",
            f"(allow {tee_client} oeminfo_nvm_socket (sock_file {W_FILE}))",
            f"(allow {tee_client} oeminfo_nvm (unix_stream_socket (connectto)))",
        ]

    # Huawei GP TEE (teecd, libteec-2-0) & oeminfo_nvm_server authenticate callers via /proc/<pid>/{cmdline,exe}
    for auth_srv in [f"tee{v}", "hal_libteec_default", "oeminfo_nvm"]:
        for auth_cli in [
            f"tee{v}",
            "hal_libteec_default",
            "oeminfo_nvm",
            "hal_keymaster_default",
            "hal_gatekeeper_default",
            "hal_fingerprint_default",
            "hal_drm_widevine",
            "hal_face_default",
            "hal_camera_default",
            "hal_audio_default",
            "hal_sensors_default",
            "hal_motion_default",
            "hal_bsoh_default",
            "vendor_powerct",
            f"system_server{v}",
        ]:
            lines += [
                f"(allow {auth_srv} {auth_cli} (dir (ioctl read getattr lock open search)))",
                f"(allow {auth_srv} {auth_cli} (file (ioctl read getattr lock open)))",
                f"(allow {auth_srv} {auth_cli} (lnk_file (read getattr)))",
            ]

    lines += [
        f"(allow hal_gatekeeper_default gatekeeper_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow hal_gatekeeper_default gatekeeper_vendor_data_file (file {CREATE_FILE}))",
        f"(allow hal_drm_widevine mediadrm_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow hal_drm_widevine mediadrm_vendor_data_file (file {CREATE_FILE}))",
        f"(allow hal_drm_widevine ion_device{v} (chr_file {RW_FILE}))",
        "",
        ";; vendor_hisi_init (/vendor/bin/hisi_init: reads NVE MACs & chip type, writes macwlan/macbt, sets properties)",
        "(allow vendor_hisi_init self (capability (chown fowner fsetid)))",
        "(allow vendor_hisi_init self (cap_userns (chown fowner fsetid)))",
        f"(allow vendor_hisi_init block_device{v} (dir {R_DIR}))",
        f"(allow vendor_hisi_init nve_block_device (blk_file {R_FILE}))",
        f"(allow vendor_hisi_init nve_block_device (chr_file {R_FILE}))",
        f"(allow vendor_hisi_init wifi_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow vendor_hisi_init wifi_vendor_data_file (file {CREATE_FILE}))",
        f"(allow vendor_hisi_init vendor_bt_data_file (dir {CREATE_DIR}))",
        f"(allow vendor_hisi_init vendor_bt_data_file (file {CREATE_FILE}))",
        f"(allow vendor_hisi_init vendor_file{v} (file {R_FILE}))",
        f"(allow vendor_hisi_init vendor_configs_file{v} (dir {R_DIR}))",
        f"(allow vendor_hisi_init vendor_configs_file{v} (file {R_FILE}))",
        f"(allow vendor_hisi_init proc_cmdline{v} (file {R_FILE}))",
        f"(allow vendor_hisi_init proc{v} (file {R_FILE}))",
        f"(allow vendor_hisi_init proc{v} (lnk_file {R_LNK}))",
        f"(allow vendor_hisi_init sysfs_dt_firmware_android{v} (dir {R_DIR}))",
        f"(allow vendor_hisi_init sysfs_dt_firmware_android{v} (file {R_FILE}))",
        f"(allow vendor_hisi_init sysfs_dt_firmware_android{v} (lnk_file {R_LNK}))",
        f"(allow vendor_hisi_init property_socket{v} (sock_file (write)))",
        f"(allow vendor_hisi_init init{v} (unix_stream_socket (connectto)))",
        "(allow vendor_hisi_init vendor_hisi_prop (property_service (set)))",
        f"(allow vendor_hisi_init vendor_hisi_prop (file {R_PROP}))",
        "",
        ";; kernel: hisi_nve thread & request_firmware() for Hi1103 Wi-Fi/BT, ISP camera, HiFi DSP",
        f"(allow kernel{v} block_device{v} (dir (search)))",
        f"(allow kernel{v} nve_block_device (blk_file {RW_FILE}))",
        f"(allow kernel{v} hi110x_vendor_file (dir {R_DIR}))",
        f"(allow kernel{v} hi110x_vendor_file (file {R_FILE}))",
        f"(allow kernel{v} isp_vendor_file (dir {R_DIR}))",
        f"(allow kernel{v} isp_vendor_file (file {R_FILE}))",
        f"(allow kernel{v} hifi_vendor_file (dir {R_DIR}))",
        f"(allow kernel{v} hifi_vendor_file (file {R_FILE}))",
        f"(allow kernel{v} hwemerffu_fw_file (file {R_FILE}))",
        "",
        ";; ============================================================================",
        ";; 4. Hi1103 Connectivity (Wi-Fi, Bluetooth, GNSS: hi110x_daemon, wifi/bt/gnss HALs)",
        ";; ============================================================================",
        "(allow hi110x_daemon self (capability (chown fowner fsetid net_admin net_raw sys_module sys_nice)))",
        "(allow hi110x_daemon self (cap_userns (chown fowner fsetid net_admin net_raw sys_module sys_nice)))",
        "(allow hi110x_daemon self (capability2 (block_suspend wake_alarm)))",
        "(allow hi110x_daemon self (cap2_userns (block_suspend wake_alarm)))",
        f"(allow hi110x_daemon vendor_shell_exec{v} (file {RX_FILE}))",
        f"(allow hi110x_daemon vendor_toolbox_exec{v} (file {RX_FILE}))",
        f"(allow hi110x_daemon vendor_file{v} (file {RX_FILE}))",
        f"(allow hi110x_daemon vendor_configs_file{v} (dir {R_DIR}))",
        f"(allow hi110x_daemon vendor_configs_file{v} (file {R_FILE}))",
        f"(allow hi110x_daemon vendor_configs_file{v} (lnk_file {R_LNK}))",
        f"(allow hi110x_daemon hi110x_vendor_file (dir {R_DIR}))",
        f"(allow hi110x_daemon hi110x_vendor_file (file {R_FILE}))",
        f"(allow hi110x_daemon hi110x_dev (chr_file (ioctl read write getattr setattr lock append map open watch watch_reads)))",
        f"(allow hi110x_daemon hci_attach_dev{v} (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon gps_device (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon flp_device (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon ar_device (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon modem_device (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon radio_device{v} (chr_file {RW_FILE}))",
        f"(allow hi110x_daemon sysfs_hi110x (dir {R_DIR}))",
        "(allow hi110x_daemon sysfs_hi110x (file (ioctl read write getattr setattr lock append map open watch watch_reads)))",
        f"(allow hi110x_daemon sysfs_hi110x (lnk_file {R_LNK}))",
        f"(allow hi110x_daemon sysfs_wake_lock{v} (file {RW_FILE}))",
        f"(allow hi110x_daemon hi110x_data_file (dir {CREATE_DIR}))",
        f"(allow hi110x_daemon hi110x_data_file (file {CREATE_FILE}))",
        f"(allow hi110x_daemon hi110x_data_file (lnk_file {CREATE_LNK}))",
        f"(allow hi110x_daemon hi110x_data_file (sock_file {CREATE_SOCK}))",
        f"(allow hi110x_daemon hi110x_data_file (fifo_file {CREATE_FILE}))",
        f"(allow hi110x_daemon data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hi110x_daemon data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hi110x_daemon wifi_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow hi110x_daemon wifi_vendor_data_file (file {CREATE_FILE}))",
        f"(allow hi110x_daemon wpa_data_file (dir {CREATE_DIR}))",
        f"(allow hi110x_daemon wpa_data_file (file {CREATE_FILE}))",
        f"(allow hi110x_daemon proc{v} (file {R_FILE}))",
        f"(allow hi110x_daemon proc{v} (lnk_file {R_LNK}))",
        f"(allow hi110x_daemon sysfs_dt_firmware_android{v} (dir {R_DIR}))",
        f"(allow hi110x_daemon sysfs_dt_firmware_android{v} (file {R_FILE}))",
        f"(allow hi110x_daemon sysfs_dt_firmware_android{v} (lnk_file {R_LNK}))",
        f"(allow hi110x_daemon kmsg_device{v} (chr_file {W_FILE}))",
        f"(allow hi110x_daemon self (unix_stream_socket {STREAM_SOCK_PERMS}))",
        f"(allow hi110x_daemon self (unix_dgram_socket {DGRAM_SOCK_PERMS}))",
        f"(allow hi110x_daemon self (udp_socket {NETLINK_SOCK_PERMS}))",
        f"(allow hi110x_daemon self (netlink_socket {NETLINK_SOCK_PERMS}))",
        f"(allow hi110x_daemon self (netlink_generic_socket {NETLINK_SOCK_PERMS}))",
        f"(allow hi110x_daemon self (netlink_route_socket (read write create getattr setattr lock append map bind connect getopt setopt shutdown nlmsg_read nlmsg_write)))",
        f"(allow hi110x_daemon property_socket{v} (sock_file (write)))",
        f"(allow hi110x_daemon init{v} (unix_stream_socket (connectto)))",
        "(allow hi110x_daemon vendor_hisi_prop (property_service (set)))",
        f"(allow hi110x_daemon vendor_hisi_prop (file {R_PROP}))",
        "",
        ";; Wi-Fi HALs (hal_wifi_default, hal_wifi_supplicant_default, hal_wifi_hostapd_default)",
    ]

    for wdom in ["hal_wifi_default", "hal_wifi_supplicant_default", "hal_wifi_hostapd_default"]:
        lines += [
            f"(allow {wdom} wifi_vendor_data_file (dir {CREATE_DIR}))",
            f"(allow {wdom} wifi_vendor_data_file (file {CREATE_FILE}))",
            f"(allow {wdom} wifi_vendor_data_file (sock_file {CREATE_SOCK}))",
            f"(allow {wdom} wifi_vendor_wpa_socket (dir {CREATE_DIR}))",
            f"(allow {wdom} wifi_vendor_wpa_socket (sock_file {CREATE_SOCK}))",
            f"(allow {wdom} wpa_data_file (dir {CREATE_DIR}))",
            f"(allow {wdom} wpa_data_file (file {CREATE_FILE}))",
            f"(allow {wdom} wpa_data_file (sock_file {CREATE_SOCK}))",
            f"(allow {wdom} hostapd_data_file (dir {CREATE_DIR}))",
            f"(allow {wdom} hostapd_data_file (file {CREATE_FILE}))",
            f"(allow {wdom} hostapd_data_file (sock_file {CREATE_SOCK}))",
            f"(allow {wdom} hi110x_data_file (dir {R_DIR}))",
            f"(allow {wdom} hi110x_data_file (file {R_FILE}))",
            f"(allow {wdom} hi110x_data_file (lnk_file {R_LNK}))",
            f"(allow {wdom} hi110x_vendor_file (dir {R_DIR}))",
            f"(allow {wdom} hi110x_vendor_file (file {R_FILE}))",
            f"(allow {wdom} hi110x_dev (chr_file {RW_FILE}))",
            f"(allow {wdom} wlanfty_device (chr_file {RW_FILE}))",
            f"(allow {wdom} sysfs_hi110x (dir {R_DIR}))",
            f"(allow {wdom} sysfs_hi110x (file {RW_FILE}))",
            f"(allow {wdom} data_vendor_log_file (dir {CREATE_DIR}))",
            f"(allow {wdom} data_vendor_log_file (file {CREATE_FILE}))",
        ]

    lines += [
        "",
        ";; Bluetooth & GNSS HALs (hal_bluetooth_default, hal_gnss_default)",
        f"(allow hal_bluetooth_default vendor_bt_data_file (dir {CREATE_DIR}))",
        f"(allow hal_bluetooth_default vendor_bt_data_file (file {CREATE_FILE}))",
        f"(allow hal_bluetooth_default hi110x_dev (chr_file {RW_FILE}))",
        f"(allow hal_bluetooth_default hci_attach_dev{v} (chr_file {RW_FILE}))",
        f"(allow hal_bluetooth_default sysfs_hi110x (dir {R_DIR}))",
        f"(allow hal_bluetooth_default sysfs_hi110x (file {RW_FILE}))",
        f"(allow hal_bluetooth_default hi110x_data_file (dir {R_DIR}))",
        f"(allow hal_bluetooth_default hi110x_data_file (file {R_FILE}))",
        f"(allow hal_bluetooth_default hi110x_data_file (lnk_file {R_LNK}))",
        "",
        f"(allow hal_gnss_default hi110x_data_file (dir {CREATE_DIR}))",
        f"(allow hal_gnss_default hi110x_data_file (file {CREATE_FILE}))",
        f"(allow hal_gnss_default hi110x_data_file (lnk_file {R_LNK}))",
        f"(allow hal_gnss_default hi110x_data_file (sock_file {CREATE_SOCK}))",
        f"(allow hal_gnss_default hi110x_data_file (fifo_file {CREATE_FILE}))",
        f"(allow hal_gnss_default data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hal_gnss_default data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hal_gnss_default hi110x_dev (chr_file {RW_FILE}))",
        f"(allow hal_gnss_default gps_device (chr_file {RW_FILE}))",
        f"(allow hal_gnss_default flp_device (chr_file {RW_FILE}))",
        f"(allow hal_gnss_default ar_device (chr_file {RW_FILE}))",
        f"(allow hal_gnss_default sysfs_hi110x (dir {R_DIR}))",
        f"(allow hal_gnss_default sysfs_hi110x (file {RW_FILE}))",
        f"(allow hal_gnss_default sysfs_wake_lock{v} (file {RW_FILE}))",
        "(allow hal_gnss_default self (capability2 (block_suspend)))",
        "(allow hal_gnss_default self (cap2_userns (block_suspend)))",
        "(allow hal_gnss_default hi110x_daemon (unix_stream_socket (connectto)))",
        "(allow hal_gnss_default hi110x_daemon (unix_dgram_socket (sendto)))",
        "(allow hi110x_daemon hal_gnss_default (unix_stream_socket (connectto)))",
        "(allow hi110x_daemon hal_gnss_default (unix_dgram_socket (sendto)))",
        "",
        ";; ============================================================================",
        ";; 5. Audio, SmartPA Quad Speakers, USB-C Audio & Dolby ODM HAL (hal_audio_default)",
        ";; ============================================================================",
        f"(allow hal_audio_default audio_device{v} (dir {R_DIR}))",
        f"(allow hal_audio_default audio_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_audio_default smartpakit_device (chr_file {RW_FILE}))",
        f"(allow hal_audio_default hifi_vendor_file (dir {R_DIR}))",
        f"(allow hal_audio_default hifi_vendor_file (file {R_FILE}))",
        f"(allow hal_audio_default audio_vendor_data_file (file {R_FILE}))",
        f"(allow hal_audio_default sysfs_power (dir {R_DIR}))",
        f"(allow hal_audio_default sysfs_power (file {R_FILE}))",
        f"(allow hal_audio_default sysfs_power (lnk_file {R_LNK}))",
        f"(allow hal_audio_default sysfs_sensors (dir {R_DIR}))",
        f"(allow hal_audio_default sysfs_sensors (file {RW_FILE}))",
        f"(allow hal_audio_default sysfs_sensors (lnk_file {R_LNK}))",
        f"(allow hal_audio_default oeminfo_nvm_socket (sock_file {W_FILE}))",
        "(allow hal_audio_default oeminfo_nvm (unix_stream_socket (connectto)))",
        f"(allow hal_audio_default nve_block_device (blk_file {R_FILE}))",
        f"(allow hal_audio_default nve_block_device (chr_file {R_FILE}))",
        f"(allow hal_audio_default hwlog_device (chr_file {RW_FILE}))",
        f"(allow hal_audio_default data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hal_audio_default data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hal_audio_default self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        "",
        ";; ============================================================================",
        ";; 6. Camera, ISP, HiAI NPU, JPEG, Video Decoder & OMX (CameraDaemon, hiaiserver, omx)",
        ";; ============================================================================",
        "(allow hal_camera_default self (capability (sys_nice)))",
        "(allow hal_camera_default self (cap_userns (sys_nice)))",
        f"(allow hal_camera_default cgroup{v} (dir (search)))",
        f"(allow hal_camera_default cgroup{v} (file {W_FILE}))",
        f"(allow hal_camera_default cgroup_v2{v} (dir (search)))",
        f"(allow hal_camera_default cgroup_v2{v} (file {W_FILE}))",
        f"(allow hal_camera_default camera_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_camera_default video_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_camera_default cambuf_device (chr_file {RW_FILE}))",
        f"(allow hal_camera_default ivp_device (chr_file {RW_FILE}))",
        f"(allow hal_camera_default ipu_device (chr_file {RW_FILE}))",
        f"(allow hal_camera_default gpu_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_camera_default isp_vendor_file (dir {R_DIR}))",
        f"(allow hal_camera_default isp_vendor_file (file {R_FILE}))",
        f"(allow hal_camera_default vendor_camera_data_file (dir {CREATE_DIR}))",
        f"(allow hal_camera_default vendor_camera_data_file (file {CREATE_FILE}))",
        f"(allow hal_camera_default data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hal_camera_default data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hal_camera_default vendor_sysfs_graphics (dir {R_DIR}))",
        f"(allow hal_camera_default vendor_sysfs_graphics (file {RW_FILE}))",
        f"(allow hal_camera_default vendor_sysfs_graphics (lnk_file {R_LNK}))",
        f"(allow hal_camera_default sysfs_leds{v} (dir {R_DIR}))",
        f"(allow hal_camera_default sysfs_leds{v} (file {RW_FILE}))",
        f"(allow hal_camera_default sysfs_leds{v} (lnk_file {R_LNK}))",
        f"(allow hal_camera_default sysfs_pg (dir {R_DIR}))",
        f"(allow hal_camera_default sysfs_pg (file {RW_FILE}))",
        f"(allow hal_camera_default sysfs_sensors (dir {R_DIR}))",
        f"(allow hal_camera_default sysfs_sensors (file {RW_FILE}))",
        f"(allow hal_camera_default sysfs_sensors (lnk_file {R_LNK}))",
        f"(allow hal_camera_default sysfs_thermal{v} (dir {R_DIR}))",
        f"(allow hal_camera_default sysfs_thermal{v} (file {R_FILE}))",
        f"(allow hal_camera_default nve_block_device (blk_file {R_FILE}))",
        f"(allow hal_camera_default nve_block_device (chr_file {R_FILE}))",
        f"(allow hal_camera_default hwlog_device (chr_file {RW_FILE}))",
        f"(allow hal_camera_default proc_meminfo{v} (file {R_FILE}))",
        f"(allow hal_camera_default proc{v} (lnk_file {R_LNK}))",
        f"(allow hal_camera_default sysfs_dt_firmware_android{v} (dir {R_DIR}))",
        f"(allow hal_camera_default sysfs_dt_firmware_android{v} (file {R_FILE}))",
        f"(allow hal_camera_default sysfs_dt_firmware_android{v} (lnk_file {R_LNK}))",
        "(allow hal_camera_default hal_graphics_allocator_default (fd (use)))",
        "(allow hal_camera_default hal_graphics_composer_default (fd (use)))",
        "(allow hal_graphics_composer_default hal_camera_default (fd (use)))",
        f"(allow hal_camera_default hal_graphics_composer_hwservice{v} (hwservice_manager (find)))",
        "(allow hal_camera_default hal_graphics_composer_default (binder (call transfer)))",
        "(allow hal_graphics_composer_default hal_camera_default (binder (call transfer)))",
    ]

    for mhal in ["hal_hiaiserver_default", "hal_jpegdec_default", "hal_vdecoder_default", "hal_motion_default", "hal_touchscreen_default"]:
        lines += [
            f"(allow {mhal} hwservicemanager{v} (binder (call transfer)))",
            f"(allow hwservicemanager{v} {mhal} (binder (call transfer)))",
            f"(allow {mhal} hwservicemanager_prop{v} (file {R_PROP}))",
        ]

    lines += [
        f"(allow hal_hiaiserver_default ipu_device (chr_file {RW_FILE}))",
        f"(allow hal_hiaiserver_default gpu_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_hiaiserver_default ion_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_hiaiserver_default hiai_vendor_data_file (dir {CREATE_DIR}))",
        f"(allow hal_hiaiserver_default hiai_vendor_data_file (file {CREATE_FILE}))",
        f"(allow hal_hiaiserver_default data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hal_hiaiserver_default data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hal_hiaiserver_default sysfs_wake_lock{v} (file {RW_FILE}))",
        "(allow hal_hiaiserver_default self (capability2 (block_suspend)))",
        "(allow hal_hiaiserver_default self (cap2_userns (block_suspend)))",
        "(allow hal_hiaiserver_default hal_graphics_allocator_default (fd (use)))",
        "",
        f"(allow hal_jpegdec_default video_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_jpegdec_default ion_device{v} (chr_file {RW_FILE}))",
        "(allow hal_jpegdec_default hal_graphics_allocator_default (fd (use)))",
        "",
        f"(allow hal_vdecoder_default video_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_vdecoder_default vdec_device (chr_file {RW_FILE}))",
        f"(allow hal_vdecoder_default venc_device (chr_file {RW_FILE}))",
        f"(allow hal_vdecoder_default ion_device{v} (chr_file {RW_FILE}))",
        "(allow hal_vdecoder_default hal_graphics_allocator_default (fd (use)))",
        "",
        f"(allow mediacodec video_device{v} (chr_file {RW_FILE}))",
        f"(allow mediacodec vdec_device (chr_file {RW_FILE}))",
        f"(allow mediacodec venc_device (chr_file {RW_FILE}))",
        f"(allow mediacodec gpu_device{v} (chr_file {RW_FILE}))",
        "(allow mediacodec hal_graphics_allocator_default (fd (use)))",
        "(allow mediacodec hal_graphics_composer_default (fd (use)))",
        "",
        ";; ============================================================================",
        ";; 7. Display, HWC, Gralloc, Light & LiveDisplay",
        ";; ============================================================================",
        f"(allow hal_graphics_allocator_default graphics_device{v} (dir {R_DIR}))",
        f"(allow hal_graphics_allocator_default graphics_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_graphics_allocator_default gpu_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_graphics_allocator_default ion_device{v} (chr_file {RW_FILE}))",
        "",
        f"(allow hal_graphics_composer_default graphics_device{v} (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default graphics_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_graphics_composer_default gpu_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_graphics_composer_default ion_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_graphics_composer_default hisi_perf_ctrl_device (chr_file {RW_FILE}))",
        f"(allow hal_graphics_composer_default hwsched_device (chr_file {RW_FILE}))",
        f"(allow hal_graphics_composer_default vendor_sysfs_graphics (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default vendor_sysfs_graphics (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default vendor_sysfs_graphics (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_framebuffer (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_framebuffer (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_framebuffer (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_livedisplay_tuneable (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_livedisplay_tuneable (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_pg (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_pg (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_pg (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_leds{v} (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_leds{v} (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_leds{v} (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_hisi_backlight (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_hisi_backlight (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_hisi_backlight (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_sensors (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_sensors (file {RW_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_sensors (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default sysfs_thermal{v} (dir {R_DIR}))",
        f"(allow hal_graphics_composer_default sysfs_thermal{v} (file {R_FILE}))",
        f"(allow hal_graphics_composer_default sysfs_thermal{v} (lnk_file {R_LNK}))",
        f"(allow hal_graphics_composer_default self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        "",
        f"(allow hal_light_default sysfs_leds{v} (dir {R_DIR}))",
        f"(allow hal_light_default sysfs_leds{v} (file {RW_FILE}))",
        f"(allow hal_light_default sysfs_leds{v} (lnk_file {R_LNK}))",
        f"(allow hal_light_default sysfs_hisi_backlight (dir {R_DIR}))",
        f"(allow hal_light_default sysfs_hisi_backlight (file {RW_FILE}))",
        f"(allow hal_light_default sysfs_hisi_backlight (lnk_file {R_LNK}))",
        f"(allow hal_light_default vendor_sysfs_graphics (dir {R_DIR}))",
        f"(allow hal_light_default vendor_sysfs_graphics (file {RW_FILE}))",
        f"(allow hal_light_default vendor_sysfs_graphics (lnk_file {R_LNK}))",
        "",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_livedisplay_tuneable (dir {R_DIR}))",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_livedisplay_tuneable (lnk_file {R_LNK}))",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_pg (dir {R_DIR}))",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_pg (file {RW_FILE}))",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_framebuffer (dir {R_DIR}))",
        f"(allow hal_lineage_livedisplay_sysfs sysfs_framebuffer (file {RW_FILE}))",
        "",
        ";; ============================================================================",
        ";; 8. Touchscreen, Stylus, Sensors, Motion, Vibrator & Fingerprint",
        ";; ============================================================================",
    ]

    for tdom in ["hal_touchscreen_default", "hal_lineage_touch_default"]:
        lines += [
            f"(allow {tdom} imw_device (chr_file {RW_FILE}))",
            f"(allow {tdom} input_device{v} (dir {R_DIR}))",
            f"(allow {tdom} input_device{v} (chr_file {RW_FILE}))",
            f"(allow {tdom} sysfs_touchscreen (dir {R_DIR}))",
            f"(allow {tdom} sysfs_touchscreen (file {RW_FILE}))",
            f"(allow {tdom} sysfs_touchscreen (lnk_file {R_LNK}))",
            f"(allow {tdom} sysfs_framebuffer (dir {R_DIR}))",
            f"(allow {tdom} sysfs_framebuffer (file {RW_FILE}))",
            f"(allow {tdom} vendor_sysfs_graphics (dir {R_DIR}))",
            f"(allow {tdom} vendor_sysfs_graphics (file {R_FILE}))",
            f"(allow {tdom} sysfs_leds{v} (dir {R_DIR}))",
            f"(allow {tdom} sysfs_leds{v} (file {R_FILE}))",
            f"(allow {tdom} sysfs_leds{v} (lnk_file {R_LNK}))",
            f"(allow {tdom} self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        ]

    for sdom in ["hal_sensors_default", "hal_motion_default"]:
        lines += [
            f"(allow {sdom} sensors_device{v} (chr_file {RW_FILE}))",
            f"(allow {sdom} ar_device (chr_file {RW_FILE}))",
            f"(allow {sdom} flp_device (chr_file {RW_FILE}))",
            f"(allow {sdom} sysfs_sensors (dir {R_DIR}))",
            f"(allow {sdom} sysfs_sensors (file {RW_FILE}))",
            f"(allow {sdom} sysfs_sensors (lnk_file {R_LNK}))",
            f"(allow {sdom} oeminfo_nvm_socket (sock_file {W_FILE}))",
            f"(allow {sdom} oeminfo_nvm (unix_stream_socket (connectto)))",
            f"(allow {sdom} nve_block_device (blk_file {R_FILE}))",
            f"(allow {sdom} nve_block_device (chr_file {R_FILE}))",
        ]

    lines += [
        f"(allow hal_vibrator_default sysfs_leds{v} (dir {R_DIR}))",
        f"(allow hal_vibrator_default sysfs_leds{v} (file {RW_FILE}))",
        f"(allow hal_vibrator_default sysfs_leds{v} (lnk_file {R_LNK}))",
        f"(allow hal_vibrator_default sysfs_hisi_vibrator (dir {R_DIR}))",
        f"(allow hal_vibrator_default sysfs_hisi_vibrator (file {RW_FILE}))",
        f"(allow hal_vibrator_default sysfs_hisi_vibrator (lnk_file {R_LNK}))",
        f"(allow hal_vibrator_default sensors_device{v} (chr_file {RW_FILE}))",
        "",
        f"(allow hal_fingerprint_default fps_device (chr_file {RW_FILE}))",
        f"(allow hal_fingerprint_default fpshub_device (chr_file {RW_FILE}))",
        f"(allow hal_fingerprint_default uhid_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_fingerprint_default input_device{v} (dir {R_DIR}))",
        f"(allow hal_fingerprint_default input_device{v} (chr_file {RW_FILE}))",
        f"(allow hal_fingerprint_default sysfs_fingerprint (dir {R_DIR}))",
        f"(allow hal_fingerprint_default sysfs_fingerprint (file {RW_FILE}))",
        f"(allow hal_fingerprint_default sysfs_fingerprint (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default sysfs_touchscreen (dir {R_DIR}))",
        f"(allow hal_fingerprint_default sysfs_touchscreen (file {RW_FILE}))",
        f"(allow hal_fingerprint_default sysfs_touchscreen (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default sysfs_power (dir {R_DIR}))",
        f"(allow hal_fingerprint_default sysfs_power (file {R_FILE}))",
        f"(allow hal_fingerprint_default sysfs_power (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default sysfs_batteryinfo{v} (dir {R_DIR}))",
        f"(allow hal_fingerprint_default sysfs_batteryinfo{v} (file {R_FILE}))",
        f"(allow hal_fingerprint_default sysfs_batteryinfo{v} (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default vendor_fp_log_file (dir {CREATE_DIR}))",
        f"(allow hal_fingerprint_default vendor_fp_log_file (file {CREATE_FILE}))",
        f"(allow hal_fingerprint_default data_vendor_log_file (dir {CREATE_DIR}))",
        f"(allow hal_fingerprint_default data_vendor_log_file (file {CREATE_FILE}))",
        f"(allow hal_fingerprint_default proc{v} (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default sysfs_dt_firmware_android{v} (dir {R_DIR}))",
        f"(allow hal_fingerprint_default sysfs_dt_firmware_android{v} (file {R_FILE}))",
        f"(allow hal_fingerprint_default sysfs_dt_firmware_android{v} (lnk_file {R_LNK}))",
        f"(allow hal_fingerprint_default hwlog_device (chr_file {RW_FILE}))",
        f"(allow hal_fingerprint_default self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        "",
        ";; ============================================================================",
        ";; 9. Health, Offline Charger, Battery SOH & Power/Thermal HALs",
        ";; ============================================================================",
    ]

    for hdom in ["hal_health_default", f"charger_vendor{v}", "hal_lineage_health_default", "hal_bsoh_default"]:
        lines += [
            f"(allow {hdom} sysfs_power (dir {R_DIR}))",
            f"(allow {hdom} sysfs_power (file {RW_FILE}))",
            f"(allow {hdom} sysfs_power (lnk_file {R_LNK}))",
            f"(allow {hdom} sysfs_batteryinfo{v} (dir {R_DIR}))",
            f"(allow {hdom} sysfs_batteryinfo{v} (file {RW_FILE}))",
            f"(allow {hdom} sysfs_batteryinfo{v} (lnk_file {R_LNK}))",
            f"(allow {hdom} self (netlink_kobject_uevent_socket {NETLINK_SOCK_PERMS}))",
        ]

    lines += [
        f"(allow charger_vendor{v} graphics_device{v} (dir {R_DIR}))",
        f"(allow charger_vendor{v} graphics_device{v} (chr_file {RW_FILE}))",
        f"(allow charger_vendor{v} input_device{v} (dir {R_DIR}))",
        f"(allow charger_vendor{v} input_device{v} (chr_file {R_FILE}))",
        f"(allow charger_vendor{v} sysfs_leds{v} (dir {R_DIR}))",
        f"(allow charger_vendor{v} sysfs_leds{v} (file {RW_FILE}))",
        f"(allow charger_vendor{v} sysfs_leds{v} (lnk_file {R_LNK}))",
        f"(allow charger_vendor{v} sysfs_hisi_backlight (dir {R_DIR}))",
        f"(allow charger_vendor{v} sysfs_hisi_backlight (file {RW_FILE}))",
        f"(allow charger_vendor{v} sysfs_hisi_backlight (lnk_file {R_LNK}))",
        f"(allow charger_vendor{v} vendor_sysfs_graphics (dir {R_DIR}))",
        f"(allow charger_vendor{v} vendor_sysfs_graphics (file {RW_FILE}))",
        f"(allow charger_vendor{v} vendor_sysfs_graphics (lnk_file {R_LNK}))",
        f"(allow charger_vendor{v} sysfs_framebuffer (dir {R_DIR}))",
        f"(allow charger_vendor{v} sysfs_framebuffer (file {RW_FILE}))",
        f"(allow charger_vendor{v} sysfs_framebuffer (lnk_file {R_LNK}))",
        f"(allow charger_vendor{v} vendor_configs_file{v} (dir {R_DIR}))",
        f"(allow charger_vendor{v} vendor_configs_file{v} (file {R_FILE}))",
        f"(allow charger_vendor{v} vendor_configs_file{v} (lnk_file {R_LNK}))",
        "",
        f"(allow hal_bsoh_default splash_data_file (dir {CREATE_DIR}))",
        f"(allow hal_bsoh_default splash_data_file (file {CREATE_FILE}))",
        f"(allow hal_bsoh_default oeminfo_nvm_socket (sock_file {W_FILE}))",
        "(allow hal_bsoh_default oeminfo_nvm (unix_stream_socket (connectto)))",
        f"(allow hal_bsoh_default self (netlink_socket {NETLINK_SOCK_PERMS}))",
        f"(allow hal_bsoh_default self (netlink_generic_socket {NETLINK_SOCK_PERMS}))",
        "",
        f"(allow hal_power_default device_latency (chr_file {RW_FILE}))",
        f"(allow hal_power_default governor_device (chr_file {RW_FILE}))",
        f"(allow hal_power_default hisi_perf_ctrl_device (chr_file {RW_FILE}))",
        f"(allow hal_power_default hwsched_device (chr_file {RW_FILE}))",
        f"(allow hal_power_default eas_dev (file {RW_FILE}))",
        f"(allow hal_power_default sysfs_pg (dir {R_DIR}))",
        f"(allow hal_power_default sysfs_pg (file {RW_FILE}))",
        f"(allow hal_power_default sysfs_pg (lnk_file {R_LNK}))",
        f"(allow hal_power_default sysfs_eas (dir {R_DIR}))",
        f"(allow hal_power_default sysfs_eas (file {RW_FILE}))",
        f"(allow hal_power_default sysfs_cpufreq (dir {R_DIR}))",
        f"(allow hal_power_default sysfs_cpufreq (file {RW_FILE}))",
        f"(allow hal_power_default sysfs_thermal{v} (dir {R_DIR}))",
        f"(allow hal_power_default sysfs_thermal{v} (file {RW_FILE}))",
        f"(allow hal_power_default sysfs_thermal{v} (lnk_file {R_LNK}))",
        f"(allow hal_power_default sysfs_power (dir {R_DIR}))",
        f"(allow hal_power_default sysfs_power (file {RW_FILE}))",
        "",
        f"(allow hal_thermal_default sysfs_thermal{v} (dir {R_DIR}))",
        f"(allow hal_thermal_default sysfs_thermal{v} (file {RW_FILE}))",
        f"(allow hal_thermal_default sysfs_thermal{v} (lnk_file {R_LNK}))",
        f"(allow hal_thermal_default sysfs_pg (dir {R_DIR}))",
        f"(allow hal_thermal_default sysfs_pg (file {R_FILE}))",
        "",
        ";; ============================================================================",
        ";; 10. MicroSD Card (sd_device), Factory Partition Fsck/Restorecon & Init Permissions",
        ";; ============================================================================",
        f"(allow vold{v} sd_device (blk_file (ioctl read write getattr setattr lock append map open watch watch_reads)))",
        f"(allow fsck_untrusted{v} sd_device (blk_file {RW_FILE}))",
        f"(allow blkid_untrusted{v} sd_device (blk_file {R_FILE}))",
        f"(allow fsck{v} teecd_blkdev (blk_file {RW_FILE}))",
        f"(allow fsck{v} splash_block_device (blk_file {RW_FILE}))",
        "",
        f"(allow init{v} sysfs_power (dir {R_DIR}))",
        f"(allow init{v} sysfs_power (file (ioctl read write getattr setattr lock append map open watch watch_reads)))",
        f"(allow init{v} sysfs_power (lnk_file {R_LNK}))",
        f"(allow init{v} sysfs_hi110x (dir {R_DIR}))",
        f"(allow init{v} sysfs_hi110x (file (ioctl read write getattr setattr lock append map open watch watch_reads)))",
        f"(allow vendor_init{v} unlabeled{v} (dir (ioctl read getattr lock open watch watch_reads search relabelfrom)))",
        f"(allow vendor_init{v} unlabeled{v} (file (ioctl read getattr lock open watch watch_reads relabelfrom)))",
        f"(allow vendor_init{v} unlabeled{v} (lnk_file (read getattr relabelfrom)))",
        f"(allow vendor_init{v} proc{v} (file (write lock append map open)))",
        f"(allow vendor_init{v} proc_watermark_scale_factor{v} (file (write lock append map open)))",
        f"(allow vendor_init{v} proc_extra_free_kbytes{v} (file (write lock append map open)))",
        f"(allow vendor_init{v} eas_dev (file {RW_FILE}))",
        f"(allow vendor_init{v} vendor_hisi_prop (property_service (set)))",
        f"(allow vendor_init{v} vendor_hisi_prop (file {R_PROP}))",
        "",
        f"(allow system_server{v} sysfs_fingerprint (dir {R_DIR}))",
        f"(allow system_server{v} sysfs_fingerprint (file {R_FILE}))",
        f"(allow system_server{v} sysfs_fingerprint (lnk_file {R_LNK}))",
        f"(allow system_server{v} eas_dev (file {RW_FILE}))",
        "",
        f"(allow system_app{v} sysfs_zram{v} (dir {R_DIR}))",
        f"(allow system_app{v} sysfs_zram{v} (file {R_FILE}))",
        f"(allow system_app{v} sysfs_zram{v} (lnk_file {R_LNK}))",
        "",
        ";; ============================================================================",
        ";; 11. Literal-Prefix genfscon Rules (Replacing Broken Upstream Regex Entries)",
        ";; ============================================================================",
        '(genfscon sysfs "/devices/platform/huawei,camcfgdev" (u object_r vendor_sysfs_graphics ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/hisi_fb.2097153/leds" (u object_r sysfs_hisi_backlight ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/hisi_fb.2097153" (u object_r vendor_sysfs_graphics ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/e8600000.hisi_fb" (u object_r vendor_sysfs_graphics ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/huawei_charger" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/huawei_batt_info" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/huawei_batt_soh" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/battery" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/hw_typec" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/hw_power" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/hw_usb" (u object_r sysfs_power ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/hw_thermal" (u object_r sysfs_pg ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/shell_frame" (u object_r sysfs_pg ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/shell_front" (u object_r sysfs_pg ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/shell_back" (u object_r sysfs_pg ((s0) (s0))))',
        '(genfscon sysfs "/kernel/perfhub" (u object_r sysfs_pg ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/fingerprint" (u object_r sysfs_fingerprint ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/hisi_vibrator@fff34000/leds" (u object_r sysfs_hisi_vibrator ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/fff34000.pmic/fff34000.pmic:pmic_vibrator" (u object_r sysfs_hisi_vibrator ((s0) (s0))))',
        '(genfscon sysfs "/devices/platform/huawei_touch" (u object_r sysfs_touchscreen ((s0) (s0))))',
        '(genfscon sysfs "/touchscreen" (u object_r sysfs_touchscreen ((s0) (s0))))',
        '(genfscon sysfs "/afe_properties" (u object_r sysfs_touchscreen ((s0) (s0))))',
        '(genfscon sysfs "/class/fts" (u object_r sysfs_touchscreen ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/sensors" (u object_r sysfs_sensors ((s0) (s0))))',
        '(genfscon sysfs "/devices/virtual/ap_sensor" (u object_r sysfs_sensors ((s0) (s0))))',
        '(genfscon sysfs "/hi110x_ps" (u object_r sysfs_hi110x ((s0) (s0))))',
        '(genfscon sysfs "/hisys" (u object_r sysfs_hi110x ((s0) (s0))))',
        '(genfscon sysfs "/module/wifi_1103/parameters" (u object_r sysfs_hi110x ((s0) (s0))))',
        '(genfscon sysfs "/kernel/eas" (u object_r sysfs_eas ((s0) (s0))))',
        '(genfscon sysfs "/devices/system/cpu/cpuidle" (u object_r sysfs_eas ((s0) (s0))))',
        '(genfscon sysfs "/kernel/tui" (u object_r sysfs_hisee ((s0) (s0))))',
        END_MARKER,
        "",
    ]
    return "\n".join(lines)


def transform_vendor_cil(cil_text: str, vers: str) -> str:
    # 1. Strip any previous Schumann enforcing block so patching is 100% idempotent
    cil_text = re.sub(
        rf"{re.escape(BEGIN_MARKER)}.*?{re.escape(END_MARKER)}\n?",
        "",
        cil_text,
        flags=re.S,
    )

    # 2. Remove teecd_data_file from core_data_file_type (upstream bug that triggers AOSP neverallow!)
    def strip_teecd_from_core_data(m):
        members = [x for x in m.group(1).split() if x != "teecd_data_file"]
        return f"(typeattributeset core_data_file_type ({' '.join(members)}))"

    cil_text = re.sub(
        r"^\(typeattributeset\s+core_data_file_type\s+\(([^)]+)\)\)",
        strip_teecd_from_core_data,
        cil_text,
        flags=re.M,
    )

    # 3. Strip broken regex genfscon lines (kernel genfscon only supports literal prefixes!)
    cleaned_lines = []
    for ln in cil_text.splitlines():
        if ln.startswith("(genfscon "):
            m = re.search(r'\(genfscon\s+\S+\s+"([^"]+)"', ln)
            if m and any(c in m.group(1) for c in ("*", "?", "(", ")", "[")):
                continue
        cleaned_lines.append(ln)

    # Note: secilc requires genfscon statements or allows anywhere at top-level,
    # but keeping genfscon sorted/grouped or at end is completely valid in CIL.
    block = build_enforcing_cil(vers, "\n".join(cleaned_lines))
    return "\n".join(cleaned_lines).rstrip() + "\n\n" + block


VENDOR_FILE_CONTEXTS_ADDITIONS = [
    # Service executable labels (critical for init Enforcing domain transitions)
    ("/vendor/bin/hw/android\\.hardware\\.health-service\\.hisi", "u:object_r:hal_health_default_exec:s0"),
    ("/vendor/bin/hw/android\\.hardware\\.health-service\\.example", "u:object_r:hal_health_default_exec:s0"),
    ("/vendor/bin/powerct", "u:object_r:vendor_powerct_exec:s0"),
    ("/vendor/bin/gpu_bpf_compat", "u:object_r:vendor_gpu_bpf_compat_exec:s0"),
    # Audio, SmartPA Harman Kardon quad speakers, and USB-C headset/analog audio devices
    ("/dev/smartpakit", "u:object_r:smartpakit_device:s0"),
    ("/dev/deviceboxID", "u:object_r:audio_device:s0"),
    ("/dev/anc_hs", "u:object_r:audio_device:s0"),
    ("/dev/hi6402_hifi_misc", "u:object_r:audio_device:s0"),
    ("/dev/usb_analog_hs", "u:object_r:audio_device:s0"),
    ("/dev/usb_audio_common", "u:object_r:audio_device:s0"),
    ("/dev/usb_audio_power", "u:object_r:audio_device:s0"),
    ("/dev/soundtrigger_dma_drv", "u:object_r:audio_device:s0"),
    ("/dev/soundtrigger_socdsp_pcm_drv", "u:object_r:audio_device:s0"),
    ("/dev/voice_proxy_ctl_dev", "u:object_r:audio_device:s0"),
    ("/dev/voice_proxy_extdev", "u:object_r:audio_device:s0"),
    ("/dev/wakeup", "u:object_r:audio_device:s0"),
    ("/dev/wakeup_report", "u:object_r:audio_device:s0"),
    # Camera, ISP, IVP, JPEG & Kirin 980 NPU (/dev/ipu)
    ("/dev/ipu", "u:object_r:ipu_device:s0"),
    ("/dev/ipp_core", "u:object_r:ivp_device:s0"),
    ("/dev/rpmsg-hisi0", "u:object_r:ivp_device:s0"),
    ("/dev/hisi-fd", "u:object_r:ivp_device:s0"),
    ("/dev/ivp", "u:object_r:ivp_device:s0"),
    ("/dev/sop_unprivileged", "u:object_r:camera_device:s0"),
    ("/dev/hisi_jpu", "u:object_r:video_device:s0"),
    # Display / HWC / DisplayEngine
    ("/dev/esm", "u:object_r:graphics_device:s0"),
    ("/dev/display_sharemem_map", "u:object_r:graphics_device:s0"),
    # Touchscreen, M-Pen Lite stylus, Fingerprint, Sensors & PerfCtrl
    ("/dev/input_mt_wrapper", "u:object_r:imw_device:s0"),
    ("/dev/rmi0", "u:object_r:imw_device:s0"),
    ("/dev/ist510e_debug", "u:object_r:imw_device:s0"),
    ("/dev/fingerprinthub_ud", "u:object_r:fpshub_device:s0"),
    ("/dev/haptics", "u:object_r:sensors_device:s0"),
    ("/dev/hwvr1", "u:object_r:sensors_device:s0"),
    ("/dev/iaware_qos_ctrl", "u:object_r:hisi_perf_ctrl_device:s0"),
    # NVE, OEMInfo, Secure Storage, Hi1103 & Huawei DSM/Log character devices
    ("/dev/nve0", "u:object_r:nve_block_device:s0"),
    ("/dev/block/platform/hi_mci\\.0/by-name/nvme", "u:object_r:nve_block_device:s0"),
    ("/dev/block/bootdevice/by-name/oeminfo", "u:object_r:oeminfo_nvm_block_device:s0"),
    ("/dev/block/by-name/secure_storage", "u:object_r:teecd_blkdev:s0"),
    ("/dev/block/by-name/hisee_fs", "u:object_r:teecd_blkdev:s0"),
    ("/dev/hisi_teelog", "u:object_r:teecd_device:s0"),
    ("/dev/tf_agent", "u:object_r:teecd_device:s0"),
    ("/dev/hwaa", "u:object_r:teecd_device:s0"),
    ("/dev/hwexcp", "u:object_r:hi110x_dev:s0"),
    ("/dev/hwir", "u:object_r:hi110x_dev:s0"),
    ("/dev/hwnfc", "u:object_r:hi110x_dev:s0"),
    ("/dev/rfkill", "u:object_r:hi110x_dev:s0"),
    ("/dev/dsm", "u:object_r:hwlog_device:s0"),
    ("/dev/hwlog_dubai", "u:object_r:hwlog_device:s0"),
    ("/dev/hwlog_exception", "u:object_r:hwlog_device:s0"),
    ("/dev/hwlog_jank", "u:object_r:hwlog_device:s0"),
    # Data vendor subdirectories
    ("/data/vendor/hiai(/.*)?", "u:object_r:hiai_vendor_data_file:s0"),
    ("/data/vendor/fingerprint_dump(/.*)?", "u:object_r:vendor_fp_log_file:s0"),
    ("/data/vendor/log/fingerprint(/.*)?", "u:object_r:vendor_fp_log_file:s0"),
    ("/data/vendor/log/gps(/.*)?", "u:object_r:hi110x_data_file:s0"),
]

VENDOR_PROPERTY_CONTEXTS_ADDITIONS = [
    ("vendor.setup_hi110x_modules", "u:object_r:vendor_hisi_prop:s0"),
    ("ro.connectivity.", "u:object_r:vendor_hisi_prop:s0"),
    ("sys.conn_macs.ready", "u:object_r:vendor_hisi_prop:s0"),
    ("sys.rilprops_ready", "u:object_r:vendor_hisi_prop:s0"),
    ("persist.radio.noril", "u:object_r:vendor_hisi_prop:s0"),
    ("persist.vendor.wifi.keep_on_in_sleep", "u:object_r:vendor_hisi_prop:s0"),
]

VENDOR_HWSERVICE_CONTEXTS_ADDITIONS = [
    ("vendor.huawei.hardware.dolby.dms::IDms", "u:object_r:hal_audio_hwservice:s0"),
    ("vendor.huawei.hardware.fusd::IFusdLbs", "u:object_r:hal_gnss_hwservice:s0"),
    ("vendor.huawei.hardware.sensors::ISensors", "u:object_r:hal_sensors_hwservice:s0"),
]


def update_contexts_file(path: str, additions: list):
    if not os.path.isfile(path):
        return
    txt = open(path, "r", encoding="utf-8", errors="replace").read()
    existing_keys = set()
    for ln in txt.splitlines():
        s = ln.strip()
        if s and not s.startswith("#"):
            existing_keys.add(s.split()[0])
    appended = []
    for key, ctx in additions:
        if key not in existing_keys:
            appended.append(f"{key:<56s} {ctx}")
            existing_keys.add(key)
    if appended:
        if not txt.endswith("\n"):
            txt += "\n"
        txt += "\n# Schumann SELinux Enforcing device & service context additions\n"
        txt += "\n".join(appended) + "\n"
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write(txt)


def patch_selinux_dir(selinux_dir: str):
    vers_file = os.path.join(selinux_dir, "plat_sepolicy_vers.txt")
    cil_file = os.path.join(selinux_dir, "vendor_sepolicy.cil")
    vfc_file = os.path.join(selinux_dir, "vendor_file_contexts")
    vpc_file = os.path.join(selinux_dir, "vendor_property_contexts")
    vhw_file = os.path.join(selinux_dir, "vendor_hwservice_contexts")

    if not os.path.isfile(vers_file) or not os.path.isfile(cil_file):
        raise FileNotFoundError(f"Missing plat_sepolicy_vers.txt or vendor_sepolicy.cil in {selinux_dir}")

    vers = open(vers_file, "r", encoding="utf-8").read().strip()
    orig_cil = open(cil_file, "r", encoding="utf-8").read()
    patched_cil = transform_vendor_cil(orig_cil, vers)
    with open(cil_file, "w", encoding="utf-8", newline="\n") as f:
        f.write(patched_cil)

    update_contexts_file(vfc_file, VENDOR_FILE_CONTEXTS_ADDITIONS)
    update_contexts_file(vpc_file, VENDOR_PROPERTY_CONTEXTS_ADDITIONS)
    update_contexts_file(vhw_file, VENDOR_HWSERVICE_CONTEXTS_ADDITIONS)
    print(f"[selinux-cil] Patched {cil_file} (plat_sepolicy_vers={vers}, {len(patched_cil)} bytes)")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print(f"Usage: {sys.argv[0]} </path/to/vendor/etc/selinux>", file=sys.stderr)
        sys.exit(1)
    patch_selinux_dir(sys.argv[1])
