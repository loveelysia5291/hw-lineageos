# Huawei MediaPad M6 10.8 (`SCM-W09` / `schumann`) — LineageOS 24 (Android 17) Complete Fix & Build Suite (v3)

針對 XDA `[ROM][A17][UNOFFICIAL] LineageOS 24 Huawei MediaPad M6 (SCM-W09)` (`24.0-20261206-RELEASE-schumann`，`4.14.357-openela`)，基於正確上游核心樹 **`Huawei-Dev/android_kernel_huawei_kirin980` (`android@17`)** 與內建 `CONFIG_ARM64_BUILTIN_APPENDED_DTB_OVERRIDE=y` (`scm_w09_va.dts` + 直接 `Image.gz` 啟動架構) 的完整修復與自動編譯套件。

---

## 一、為何先前的 `boot` 刷入不開機？（根因與 v3 核心架構修正）

1. **核心樹切換至 `Huawei-Dev/android_kernel_huawei_kirin980` (`android@17`)：**
   - 舊的 `android_kernel_huawei_everest` 僅適用於 Mate 20 X (`Everest`)，缺少 `SCM-W09` (`schumann`) 必備的 `CONFIG_ARM64_BUILTIN_APPENDED_DTB_OVERRIDE=y`、`androidboot.product.hardware.sku=SCM-W09`、華為 F2FS 舊版加密相容 (`fscrypt/f2fs`)、`scm_w09_va.dts`、`tzdriver` 簽章與音訊/鍵盤/充電修補。
2. **改用原生直接 `Image.gz` + `.builtin_custom_dtb`（移除 `uniLoader` 包裝）：**
   - `Huawei-Dev` 的 `schumann` ROM **不使用 `uniLoader`**，而是將 `arch/arm64/boot/dts/hisilicon/scm_w09_va.dts` 編譯後透過 `arch/arm64/kernel/builtin_custom_dtb.S` 內嵌於核心 `.builtin_custom_dtb` 區段，直接以 `arch/arm64/boot/Image.gz` 打包為 `boot.img` (`kernel` 分區)。
   - 先前誤包一層 `uniLoader` (`k980`) 時，`uniLoader` 檢查到 `scm_w09_va.dtb` 內 `lcd_kit_scm_inx_nt35523_10p7` 為 `status = "ok"` 與 BOE DVT2 面板不符，立即回傳 `-FDT_ERR_BADSTATE` 並執行 `HANG()` 卡死，且 `CONFIG_PAYLOAD_ENTRY=0xC0080000` 與 4 GB RAM 版 `SCM-W09` 記憶體佈局衝突。v3 完全移除 `uniLoader`，100% 對齊原版 ROM 啟動流程。

---

## 二、全部核心與系統修復項目總覽

### 1. Chrome / WebView 搜尋崩潰 — LineageOS 24 官方上游修復
- [`02_kernel_huawei_kirin980/0001-UPSTREAM-capabilities-Introduce-CAP_CHECKPOINT_RESTO.patch`](02_kernel_huawei_kirin980/0001-UPSTREAM-capabilities-Introduce-CAP_CHECKPOINT_RESTO.patch)：合併 LineageOS 24 官方 Gerrit `508795` (`UPSTREAM: capabilities: Introduce CAP_CHECKPOINT_RESTORE`)，補齊 `CAP_CHECKPOINT_RESTORE = 40` 與 SELinux `COMMON_CAP2_PERMS` `"checkpoint_restore"`。單刷 `boot_schumann_permissive.img` 即可徹底修復 Chrome / WebView 閃退。

### 2. BOE DVT2 (`boedvt2-nt35523-10p7-1600p-video`) 與 INX 雙面板自動同步
- **根因：** 上游 `scm_w09_va.dts` 將 `lcd_panel_type` 寫死為 `"inx-nt35523-10p7-1600p-video"` 且將 `lcd_kit_scm_boedvt2_nt35523_10p7` 設為 `disabled`，而 `arch/arm64/kernel/setup.c` 的 `setup_machine_fdt_try_builtin()` 只從華為 Bootloader FDT 複製了 `/chosen`，未同步 Bootloader 偵測到的實體螢幕型號。
- **修法（[`02_kernel_huawei_kirin980/0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch`](02_kernel_huawei_kirin980/0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch)）：**
  1. 在 `builtin_custom_dtb.S` 預留 `32 KiB` FDT 緩衝空間 (`.space 32768`)，確保 `fdt_open_into()` / `fdt_setprop()` 絕不因空間不足失敗。
  2. 在 `setup.c` 新增非阻斷式 `builtin_dtb_sync_bootloader_panel()`，於 `early_init_dt_scan()` 前自動讀取華為 Bootloader FDT 的實際面板（BOE DVT2 或 INX），動態切換 `/huawei,lcd_config` 對應節點 `status = "ok"` 與 `/huawei,lcd_panel/lcd_panel_type`；並於 `BR_POWERON_CHARGE` 時自動轉換 `androidboot.mode=charger`。
  3. 在 `lcd_kit_disp.c` 保留 `lcd_kit_ensure_panel_device()` 雙重保險。

### 3. 螢幕亮度調整失靈、0–10% 低亮度死區與原廠 `3.0–500.0 nits` 曲線校準 (`RT8555` / `LP8556` / `hisi_blpwm` / `DisplayDeviceConfig`)
- **I2C 調光失靈修復（`0006`）：** 修復 `rt8555_probe()` 與 `lp8556_probe()` 將 I2C 測試讀值寫入 `&g_bl_info.reg[0]` 導致覆蓋 DTS `rt8555_control_mode = <0xc3>`（退回 PWM 模式導致 I2C 調光失效）的致命 Bug；消除關屏 `!g_init_status` 時的 I2C 寫入報錯。
- **Bootloader DTO 原廠背光與最高亮度參數同步（[`0007-display-boedvt2-factory-dto-color-and-low-brightness.patch`](02_kernel_huawei_kirin980/0007-display-boedvt2-factory-dto-color-and-low-brightness.patch)）：**
  - `builtin_custom_dtb.S` 緩衝擴充至 `64 KiB`，並在 `setup.c` 的 `builtin_dtb_sync_bootloader_panel()` 自動從本機 Bootloader DTO (`original_fdt`) 同步當前螢幕節點的 `lcd-kit,panel-bl-min` (`75`)、`lcd-kit,panel-bl-max`（6 串 LED 工程版 DTO `4095` 與 4 串 LED 版 DTO `3932` 自動精準對齊）、`lcd-kit,panel-bl-def` (`1638`)、`lcd-kit,imax-lcd-luminance` (`500`)、`lcd-kit,imin-lcd-luminance` (`3`)、`lcd-kit,panel-on-cmds` 以及 `realtek,rt8555` / `ti,lp8556` 電氣電流暫存器設定。
- **徹底消除 0–10% 亮度滑桿死區與假 Pixel 亮度表（`0007` + [`03_device_huawei_schumann/overrides/displayconfig/default.xml`](03_device_huawei_schumann/overrides/displayconfig/default.xml)）：**
  - **雙重根因：** (1) 原版 `vendor` RRO 套用了 Google Pixel 的線性 `2.73..389.7 nits` 表（錯誤壓低最高亮度且使 Android HLG 曲線在 0–10% 滑桿區間透過 8-bit Light HAL 僅輸出 `byteVal = 1..2`）；(2) 核心 `hisi_blpwm.c` 將所有 `< bl_min (75)` 的非零值直接死鎖截斷為 `75`，導致 0–10%+ 完全無亮度變化。
  - **修法：** 於核心 `hisi_blpwm.c` 實作 `hisi_blpwm_map_ap_backlight()`，採用華為原廠 `backlight_linear_to_exponential.h` (`level_map[idx_min..2047]`) 指數感知曲線將非零背光平滑映射至硬體 `[bl_min..bl_max]` (`3.0..500.0 nits`)，搭配 `rt8555_set_backlight()` 四捨五入 10-bit 換算；並在 `/vendor/etc/displayconfig/` 安裝精確匹配的 Schumann 原廠 `3.0..500.0 nits` `DisplayDeviceConfig`（完整釋放 500 nits 峰值自動亮度）與 `sys.brightness.disable_gamma_conversion=true`（讓 0–10% 區間擁有 26 階獨立步進，每 1% 滑動皆平滑改變實體背光）。

### 3.5 BOE DVT2 工程版螢幕原廠 3D GMP / IGM / Gamma / XCC 硬體顯色校準（`0007`）
- **根因：** Kirin 980 (DSS V501) 的 `init_acm()` 為空函式，硬體色彩管理完全由 DPP 管線的 **17×17×17 (4,913 點) 36-bit 3D `GMP` 色彩映射引擎 + `IGM` + `XCC` + `Gamma`** 負責。上游核心 `lcd_kit_effect.h` 缺少 `SCM_BOEDVT2_NT35523_10P7_PANEL` 分支（誤退回 Mate 20 預設表），且 `init_igm_gmp_xcc_gm()` 將 `GMP_EN` 寫死為 `0`、`hisi_effect_lcp_set_reg()` 甚至在前兩幀將 A/B 緩衝區覆寫為 Mate 20 AMOLED 的 `gmp_lut_table_low32bit_init`。
- **修法：** 直接提取華為原廠 `/odm/etc/display/effect/displayengine/engine_gmp_BOEDVT2_NT35523_10p7_VIDEO_TFT_1600_x_2560.xml` 的 **BOE DVT2 工程版專屬 4,913 點 36-bit 3D GMP 校準表**（同時為零售版 INX 獨立配置 `engine_gmp_INX_...xml`，兩者絕不混用），連同對應的 ODM `engine_igamma.xml` / `engine_gamma.xml` / `engine_xcc.xml` 與原廠 DTO `acm` 屬性寫入 `scm_boedvt2_nt35523_10p7_1600p_video.h` 及 `lcd_kit_effect.h`，並於開機與每次喚醒時自動寫入雙 A/B 緩衝區並開啟 `GMP_EN = 1`。

### 4. 指紋待機 0% CPU 假中斷風暴硬體遮罩、Hi1103 Wi-Fi 省電、USB MTP 與關機充電動畫
- [`0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch`](02_kernel_huawei_kirin980/0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch)：修正 `f_mtp` Microsoft OS Descriptor `if_id` 綁定、`64 KiB` bulk buffer，並對 `drivers/usb/gadget/hw_controlrequest_handle.c` 未知請求日誌限流。
- [`0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch`](02_kernel_huawei_kirin980/0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch)：待機期間偵測到 FPC 指紋假中斷風暴時直接於 GIC 硬體層遮罩 IRQ（0% 待機 CPU、0 次 TEE 喚醒），亮屏時自動恢復。
- [`0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch`](02_kernel_huawei_kirin980/0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch)：相容 64-bit AOSP `android_wifi_priv_cmd` ABI 使 `SETSUSPENDMODE 1` / `RXFILTER` 生效，縮短待機 wakelock。
- [`0008-wifi-hi1103-keep-wlan-connected-across-suspend.patch`](02_kernel_huawei_kirin980/0008-wifi-hi1103-keep-wlan-connected-across-suspend.patch)：修復關螢幕休眠時 Wi-Fi 自動斷線問題——為 Hi1103 `wal_linux_cfg80211.c` 補齊 `wiphy->wowlan` / `wowlan_config` 與 `suspend`/`resume` 回呼（防止 Linux `cfg80211` `wiphy_suspend()` 在進入 `PM_SUSPEND_MEM` 時強制呼叫 `cfg80211_leave_all()` 踢掉連線），同時在 `wal_linux_ioctl.c` 補齊 AOSP `SETSUSPENDMODE` 分派以啟用硬體 ARP Offload，並提供可選切換開關 `/sys/module/wifi_1103/parameters/keep_wifi_on_in_sleep`（預設 `Y` 永遠保持連線；亦可透過 `persist.vendor.wifi.keep_on_in_sleep=0/1` 切換）。
- [`0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch`](02_kernel_huawei_kirin980/0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch)：預設 `FB_ACTIVATE_NOW` 修復 AOSP `minui` 關機充電畫面凍結。
- [`0009-charger-stock-chargereboot-and-minui-backlight.patch`](02_kernel_huawei_kirin980/0009-charger-stock-chargereboot-and-minui-backlight.patch)：100% 還原華為平板官方充電行為——**插著充電線按關機**（`machine_restart("chargereboot")` / `BR_POWEROFF_CHARGE`）強制補上 `androidboot.mode=charger` 進入離線充電動畫，並在 `hisi_fb_bl.c` 為 `get_pd_charge_flag()` 補齊 `minui` 預設背光點亮邏輯（解決未啟用 `CONFIG_LEDS_TRIGGER_BACKLIGHT` 導致離線充電黑畫面的問題）；**完全關機狀態下插入充電線**（`BR_POWERON_CHARGE`）則直接自動開機進系統。

### 5. 完整 SELinux Enforcing（強制模式）底層權限修復與 `secilc` 預編譯策略驗證
原作者之所以將 ROM 維持在寬容模式（Permissive），是因為原版 `vendor` 與 `odm` 分區存在以下 5 大底層 SELinux 缺陷，若僅修改核心 `cmdline` 為強制模式會直接炸機或導致硬體失效：
1. **`/odm/etc/selinux/precompiled_sepolicy` 覆蓋問題：** `first_stage_init` 開機時優先載入 `/odm` 內的二進位預編譯策略，若不重新以 `secilc` 編譯 `/odm/etc/selinux/precompiled_sepolicy`，對 `/vendor/etc/selinux/vendor_sepolicy.cil` 的任何修改都不會生效。
2. **關鍵服務與 45 個華為硬體節點完全空白（0 條 `allow` 規則）：** 上游 `device/huawei/compat/sepolicy` 僅寫了 4 行空殼宣告，導致標記為 `critical` 的 `oeminfo_nvm`（失敗 4 次即強制重啟進 Fastboot）、`teecd` (`/dev/tc_ns_client` 與 RPMB)、`hi110x_daemon`（Wi-Fi / 藍牙 / GPS）、`hal_touchscreen_default`（觸控 `/dev/input_mt_wrapper`）、`CameraDaemon` / `hiaiserver`（相機 ISP / NPU）、`hal_drm_widevine`（缺少 `hal_drm_server` 屬性）、四揚聲器 SmartPA 與 Type-C 音訊全部在強制模式下被攔截。
3. **3 個 `init` 服務缺少執行域轉換（Enforcing 下直接拒絕啟動）：** `/vendor/bin/hw/android.hardware.health-service.hisi`（誤寫為 `.example` 導致電池/Health HAL 無法啟動）、`/vendor/bin/powerct`、`/vendor/bin/gpu_bpf_compat` 皆停留在 `vendor_file`，以及 `init.schumann.rc` 殘留重複的 `hw_charger` 服務與 `mediacomm@2.1-service.rc` 缺少開頭 `/`。
4. **Android 17 `contextmount_type` 唯讀限制衝突：** `fstab.kirin980` 對讀寫 ext4 分區（`/sec_storage`、`/splash2`、`/mnt/hisee_fs`）套用了舊版 `context=` 掛載參數，且上游誤將 `teecd_data_file` 放入 `core_data_file_type`，觸發平台 `neverallow`。現已改為原生 ext4 xattr 掛載搭配 `post-fs` `restorecon_recursive`。
5. **`genfscon` 誤用正則表達式：** Linux 核心 `genfscon` 僅支援字面目錄前綴比對（`strncmp`），上游寫入的 `hisi_fb.*`、`huawei_charger(/.*)?`、`hw_power(/.*)?` 等正則語法全部失效。現已由 [`06_build_automation/patch_vendor_selinux_cil.py`](06_build_automation/patch_vendor_selinux_cil.py) 全面替換為精確字面前綴，並在打包時由 [`06_build_automation/compile_split_sepolicy.py`](06_build_automation/compile_split_sepolicy.py) 呼叫官方 `secilc` 針對 Android 17 全部 **5,739 條 `neverallow`** 規則進行零衝突編譯驗證。

---

## 三、如何一鍵推送並雲端編譯（支援完整強制模式全包或單編 `boot`）

### 1. 在 Windows 一鍵登入 GitHub 帳號推送並觸發雲端編譯
直接雙擊執行 [`git_push_and_build.bat`](git_push_and_build.bat)：
1. 若尚未登入，會自動彈出官方 GitHub 登入視窗，登入後自動推送至 `https://github.com/loveelysia5291/hw-lineageos`。
2. 推送後可選擇 3 種雲端編譯模式：
   - **`[1] boot_only`（單獨編譯 `kernel` 核心映像，約 6 分鐘）**：快速產出 `kernel_schumann_enforcing.img`。
   - **`[2] full_rom_enforcing`（推薦：完整 SELinux 強制模式全包 + OTA 整包校驗簽名，約 15 分鐘）**：僅精簡產出 **`kernel_schumann_enforcing.img`** 與通過 PKCS#7 整包簽名驗證的 **`lineage-24.0-schumann-ENFORCING-FIXED.zip`**（並自動將簽名憑證寫入 `recovery.img` 的 `otacerts.zip` 與 `recovery_ramdisk`，消除 Lineage Recovery 刷機簽名警告）。
   - **`[3] full_rom_permissive`（完整寬容模式全包，約 15 分鐘）**：同樣包含完整 `vendor` / `odm` 權限修復，內置寬容模式 `boot_schumann_permissive.img` 供除錯對照。

### 2. 刷入說明（重要）
- **啟用 SELinux 強制模式（Enforcing）：**
  - **方法 A（Recovery 完整刷入，最推薦）：** 直接於 TWRP / Lineage Recovery 刷入 `lineage-24.0-schumann-ENFORCING-FIXED.zip`（不需雙清，可直接髒刷升級，會自動更新 `boot`、`vendor` 與 `odm` 預編譯策略）。
  - **方法 B（Fastboot / `fastbootd` 分區刷入）：** **切勿在未修補的原版 `vendor`/`odm` 上單獨刷入 `boot_schumann_enforcing.img`！** 必須同時刷入修補後的 `vendor_fixed.img` 與 `odm_fixed.img`：
    ```bash
    # 於 Recovery 進入 fastbootd 模式 (adb reboot fastboot)：
    fastboot flash vendor vendor_fixed.img
    fastboot flash odm odm_fixed.img
    fastboot flash boot boot_schumann_enforcing.img
    fastboot reboot
    ```
- **若僅在原版未修改 `vendor`/`odm` 上單刷核心：** 請刷入寬容版 `boot_schumann_permissive.img`（華為 Bootloader Fastboot 指令：`fastboot flash kernel boot_schumann_permissive.img`）。

---

## 四、目錄結構

- [`01_system_zygote/`](01_system_zygote/) — 可選的 Android 17 Rust `zygote` 靜默防護修補
- [`02_kernel_huawei_kirin980/`](02_kernel_huawei_kirin980/) — `Huawei-Dev/android_kernel_huawei_kirin980` (`android@17`) 9 個零偏移核心修補 (`0001`..`0009`)
- [`03_device_huawei_schumann/`](03_device_huawei_schumann/) — `device/huawei/schumann` (`kirin980`) 配置覆寫與 `hi3660` 參考 patch
- [`04_sepolicy/`](04_sepolicy/) — 通過 AOSP `neverallow` 檢查的完整 SELinux Enforcing 策略集
- [`06_build_automation/`](06_build_automation/) — 跨平台 `kernel_img_tool.py`、`build_kernel_uniloader.sh`、`patch_vendor_image.sh`、`repack_full_rom_zip.sh`、`github_cloud_builder.py`
- [`.github/workflows/build_schumann_kernel.yml`](.github/workflows/build_schumann_kernel.yml) — GitHub Actions 雲端自動編譯工作流
