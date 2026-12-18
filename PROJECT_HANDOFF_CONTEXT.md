# Huawei MediaPad M6 10.8 (`SCM-W09` / `schumann`) — LineageOS 24 (Android 17) 專案完整上下文交接手冊

> **用途說明**：本文件濃縮了本專案從零排查到目前穩定版（`schumann-fixed-run16`）的全部硬體規格、核心與系統底層架構、9 個核心補丁細節、SELinux Enforcing 預編譯策略修復、整包 PKCS#7 簽名機制與踩坑紀錄。  
> **換新電腦時**，只需將整個專案資料夾（或直接 `git clone https://github.com/loveelysia5291/hw-lineageos.git`）放到新電腦，在 AI 助手（Antigravity / Cursor / Claude 等）開啟此資料夾並請 AI 先閱讀本檔 `PROJECT_HANDOFF_CONTEXT.md`，即可無縫接續所有開發與雲端編譯工作。

---

## 一、換新電腦 3 步快速接手指南

### 步驟 1：在新電腦取得專案檔案
- **方式 A（直接從隨身碟解壓打包檔）**：解壓 `hw-lineageos-schumann-project-handoff.zip` 至任意路徑（例如 `C:\lineagos-hw`）。
- **方式 B（直接從 GitHub 拉取）**：在新電腦安裝 Git 後執行：
  ```powershell
  git clone https://github.com/loveelysia5291/hw-lineageos.git C:\lineagos-hw
  ```

### 步驟 2：登入 GitHub 並觸發雲端編譯
- 本專案所有耗時的 Linux 核心交叉編譯、`ext4`/`sdat`/`brotli` 解包重打包、`secilc` SELinux 策略編譯與 OTA PKCS#7 整包簽名，皆透過 **GitHub Actions (`ubuntu-24.04`)** 自動完成，Windows 本機只需安裝 **Git for Windows** 與 **Python 3**。
- 在新電腦雙擊 `git_push_and_build.bat`（或執行 `py -3 06_build_automation/git_push_and_build.py`），首次推送時會在視窗彈出官方 GitHub 登入驗證，登入一次後憑證會自動保存在 Windows Credential Manager。
- GitHub 倉庫 `loveelysia5291/hw-lineageos` 的 Actions Secret **`SCHUMANN_ROM_OR_KERNEL_URL`** 已經設定好原版基底 ROM 下載來源，新電腦**不需要**重新上傳 `1.6 GB` 原版 ROM 即可直接雲端編譯完整包。

### 步驟 3：在新電腦貼給 AI 助手的「一鍵接手提示詞（Prompt）」
換電腦開啟新對話時，直接複製以下這段話貼給 AI 即可：

```text
請先完整閱讀專案根目錄下的 PROJECT_HANDOFF_CONTEXT.md 與 README.md，掌握這台 Huawei MediaPad M6 10.8 (SCM-W09 / schumann，工程版 BOE DVT2 螢幕) 的 LineageOS 24 (Android 17) 核心樹、SELinux Enforcing 預編譯策略、OTA PKCS#7 雙憑證簽名與 GitHub Actions 雲端編譯架構。
請嚴格遵守 PROJECT_HANDOFF_CONTEXT.md 第七節的所有約束（包含全檔 LF 換行符、預設採用 SELinux Permissive 寬容模式以相容 Linux 4.14 gpu_bpf_compat 與 hisi_nve、不使用 uniLoader、沿用現有 OTA 簽名金鑰、以及打包預設只輸出 kernel_schumann_permissive.img 與已簽名完整包 lineage-24.0-schumann-PERMISSIVE-FIXED.zip）。閱讀完畢後告訴我你已準備好接手。
```

---

## 二、目標裝置硬體與韌體基線規格

| 項目 | 具體規格 / 數值 |
| :--- | :--- |
| **機型與代號** | Huawei MediaPad M6 10.8 吋 Wi-Fi 版（型號 `SCM-W09`，裝置代號 `schumann`） |
| **SoC / 顯示 / PMIC / 通訊** | HiSilicon Kirin 980 (`hi3680`) / DSS V501 顯示引擎 / Hi6421V700 PMIC / Hi1103 (Wi-Fi + BT + GNSS) |
| **目標面板（使用者實機）** | **BOE DVT2 工程版 LCD**（`boedvt2-nt35523-10p7-1600p-video`，`1600x2560` IPS TFT，背光 IC 為 `RT8555` / 相容 `LP8556`，原廠亮度範圍 `3.0–500.0 nits`，`bl_min=75`、6 串 LED DTO `bl_max=4095` / 4 串 DTO `3932`、`bl_def=1638`）；代碼同時動態相容零售版 `inx-nt35523-10p7-1600p-video` |
| **基底 ROM 版本** | XDA 非官方 LineageOS 24 / Android 17（`24.0-20261206-RELEASE-schumann`，Linux `4.14.357-openela`，原作者 `Huawei-Dev`） |
| **正確上游核心樹** | `https://github.com/Huawei-Dev/android_kernel_huawei_kirin980`（分支 `android@17`，基線 Commit：`2d90bd374b6a5d586efb595ea45e420d84df847a`） |
| **核心編譯 Defconfig** | `arch/arm64/configs/merge_kirin980_defconfig` |
| **核心啟動與 DTB 架構** | **不使用 `uniLoader`！** 採用 `CONFIG_ARM64_BUILTIN_APPENDED_DTB_OVERRIDE=y`，將 `arch/arm64/boot/dts/hisilicon/scm_w09_va.dts` 編譯後透過 `arch/arm64/kernel/builtin_custom_dtb.S` 嵌入核心 `.builtin_custom_dtb` 區段（預留 `64 KiB` FDT 緩衝），直接將 `arch/arm64/boot/Image.gz` 打包進 `ANDROID!` v0 `kernel` 鏡像（`25,165,824` bytes = 24 MiB，尾部帶 unsigned `AVB0` + `AVBf` footer） |
| **關鍵分區名稱** | 核心分區為 `/dev/block/by-name/kernel`（`24 MiB`）；Recovery 分區為 `/dev/block/by-name/recovery_ramdisk`（`32 MiB` = `33,554,432` bytes）；系統分區為 `system`、`vendor`、`odm`（皆為 Brotli 壓縮 `.new.dat.br` block OTA 格式） |
| **本專案 GitHub 倉庫** | `https://github.com/loveelysia5291/hw-lineageos`（分支 `main`） |
| **最新已驗證 Release** | `schumann-fixed-run16`（`https://github.com/loveelysia5291/hw-lineageos/releases/tag/schumann-fixed-run16`） |

---

## 三、全部核心補丁（`02_kernel_huawei_kirin980/0001..0009`）逐檔技術說明

所有補丁皆針對 `Huawei-Dev/android_kernel_huawei_kirin980` (`android@17`) 測試為 **零偏移（zero fuzz）乾淨套用**，並由 `.github/workflows/verify_patches.yml` 在每次 Push 時自動驗證：

1. **`0001-UPSTREAM-capabilities-Introduce-CAP_CHECKPOINT_RESTO.patch`**
   - **解決問題**：LineageOS 24 (Android 17) 的 Chrome / WebView 沙盒啟動時請求 `CAP_CHECKPOINT_RESTORE (40)`，舊版 `4.14` 核心僅支援到 `39` 導致搜尋或開網頁直接崩潰。
   - **修改點**：移植官方 Gerrit `508795`，新增 `CAP_CHECKPOINT_RESTORE = 40` 與 SELinux `COMMON_CAP2_PERMS` `"checkpoint_restore"`。

2. **`0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch`**
   - **解決問題**：Windows MTP 連線不穩與 USB 控制請求日誌刷屏。
   - **修改點**：修正 `f_mtp.c` Microsoft OS Descriptor `if_id` 綁定、將 MTP bulk buffer 調為 `64 KiB`，並對 `hw_controlrequest_handle.c` 未知請求日誌限流。

3. **`0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch`**
   - **解決問題**：待機熄屏期間 FPC 指紋感測器產生假中斷風暴，瘋狂喚醒 CPU 與 TEE 耗電。
   - **修改點**：熄屏期間偵測到連續假中斷時直接於 GIC 硬體層遮罩指紋 IRQ（達成待機 0% CPU 佔用），亮屏（FB unblank）時自動解除遮罩恢復指紋辨識。

4. **`0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch`**
   - **解決問題**：64-bit AOSP `wpa_supplicant` 傳入的 `android_wifi_priv_cmd` 結構體與華為舊版驅動 ABI 不一致，導致私用控制命令解析失敗與待機 wakelock 過長。
   - **修改點**：修正 `wal_linux_ioctl.c` 64-bit/compat `android_wifi_priv_cmd` 結構讀取與 `RXFILTER` / 省電逾時參數。

5. **`0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch`**
   - **解決問題**：AOSP `minui`（Recovery / 離線充電動畫）呼叫 `FBIOPUT_VSCREENINFO` 翻頁時未帶 `FB_ACTIVATE_NOW`，導致畫面凍結在第一幀。
   - **修改點**：在 `hisi_fb_main.c` 預設補上 `FB_ACTIVATE_NOW`。

6. **`0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch`**
   - **解決問題**：
     1. 上游 `scm_w09_va.dts` 寫死啟用零售版 `inx-nt35523-10p7-1600p-video` 並停用 `boedvt2`，導致工程版 BOE DVT2 面板顯示異常。
     2. `rt8555_probe()` / `lp8556_probe()` 用 `&g_bl_info.reg[0]` 接收 I2C 測試讀值，意外把 DTS 設定的 `rt8555_control_mode = <0xc3>`（I2C 調光模式）覆寫掉，退回 PWM 模式導致調整亮度完全無反應。
   - **修改點**：在 `arch/arm64/kernel/setup.c` 新增 `builtin_dtb_sync_bootloader_panel()`，開機早期直接從華為 Bootloader 傳入的 `original_fdt` 讀取真實面板型號動態啟用 `boedvt2` 或 `inx`；並修復 `rt8555.c` / `lp8556.c` 暫存器覆寫 Bug。

7. **`0007-display-boedvt2-factory-dto-color-and-low-brightness.patch`**
   - **解決問題**：
     1. **0–10% 亮度滑桿死區與峰值亮度被壓低**：原版 `vendor` 套用假 Pixel 亮度表（`2.73–389.7 nits`），且 `hisi_blpwm.c` 將所有 `< bl_min (75)` 的數值直接截斷為 `75`，導致 0–10% 滑動亮度完全不變。
     2. **BOE DVT2 工程版螢幕顯色不準**：Kirin 980 DSS V501 硬體色彩管理依賴 DPP 管線 **17×17×17 (4,913 點) 36-bit 3D `GMP` + `IGM` + `XCC` + `Gamma`**，但上游 `lcd_kit_effect.h` 缺少 `SCM_BOEDVT2_NT35523_10P7_PANEL` 分支（誤套用 Mate 20 AMOLED 表且關閉 `GMP_EN`）。
   - **修改點**：
     - `builtin_custom_dtb.S` 擴充至 `64 KiB` FDT 空間，在 `setup.c` 從本機 Bootloader DTO 自動同步 `bl_min` (`75`)、`bl_max` (`4095`/`3932`)、`bl_def` (`1638`)、`imax-lcd-luminance` (`500`)、`imin-lcd-luminance` (`3`)、`panel-on-cmds` 與 `rt8555`/`lp8556` 電流參數。
     - `hisi_blpwm.c` 實作華為原廠 `backlight_linear_to_exponential.h` 指數感知映射 `hisi_blpwm_map_ap_backlight()`，搭配 `03_device_huawei_schumann/overrides/displayconfig/default.xml`（起點必須為 `<value>0.00000000</value>` -> `3.000 nits` 至 `1.00000000` -> `500.000 nits`，以符合 Android 17 `BrightnessSynchronizer.brightnessIntToFloat(1) == 0.0f` 之 `DisplayDeviceConfig` 約束，避免 `system_server` 拋出 `IllegalStateException` 卡二屏）與 `sys.brightness.disable_gamma_conversion=true`，讓 0–10% 擁有 26 階平滑獨立步進並釋放 500 nits 最高亮度。
     - 將華為原廠 `/odm/etc/display/effect/displayengine/engine_gmp_BOEDVT2_NT35523_10p7_VIDEO_TFT_1600_x_2560.xml` 專屬 4,913 點 36-bit 3D GMP 色彩表（以及 INX 獨立表、IGM/Gamma/XCC）寫入 `scm_boedvt2_nt35523_10p7_1600p_video.h` 與 `lcd_kit_effect.h`，開機與喚醒時寫入雙 A/B LUT 緩衝並啟用 `GMP_EN = 1`。

8. **`0008-wifi-hi1103-keep-wlan-connected-across-suspend.patch`**
   - **解決問題**：關螢幕進入深度休眠（`PM_SUSPEND_MEM`）時 Wi-Fi 自動斷線，亮屏才重連。根因是 `wal_linux_cfg80211.c` 未註冊 `wiphy->wowlan` / `wowlan_config`，導致 Linux `net/wireless/sysfs.c` `wiphy_suspend()` 強制執行 `cfg80211_leave_all()` (`WLAN_REASON_DEAUTH_LEAVING`) 踢掉 Wi-Fi。
   - **修改點**：
     - 為 Hi1103 註冊 `g_wal_wowlan_support`、預先配置 `wowlan_config` 並綁定 `wal_cfg80211_suspend` / `resume`。
     - 在 `wal_linux_ioctl.c` 補齊 AOSP `"SETSUSPENDMODE"` / `"SETSUSPENDOPT"` 分派，休眠時自動啟動 Hi1103 硬體 ARP Offload 省電不斷線。
     - 提供動態開關 `/sys/module/wifi_1103/parameters/keep_wifi_on_in_sleep`（預設 `Y` 休眠保持連線；設為 `N` 則休眠自動斷線省電），並與 Android 屬性 `persist.vendor.wifi.keep_on_in_sleep` (`1` / `0`) 雙向連動。

9. **`0009-charger-stock-chargereboot-and-minui-backlight.patch`**
   - **解決問題**：還原華為官方充電開關機邏輯，並修復離線充電模式黑屏無背光。
   - **修改點**：
     - **插充電線關機**：`hisi_pm_system_off()` 偵測到 VBUS 供電會執行 `machine_restart("chargereboot")`。華為 Schumann Bootloader 的 `bootargs` **不會**帶 `androidboot.mode=normal`，因此 `setup.c` 的 `builtin_dtb_copy_chosen_props()` 偵測到 `reboot_reason=chargereboot`、`normal_reset_type=chargereboot` 或 `normal_reset_type=BR_POWEROFF_CHARGE`（且非 Recovery）時，主動在 `bootargs` 尾端附加 `" androidboot.mode=charger"` 進入離線充電動畫。
     - **離線充電背光點亮**：核心未開 `CONFIG_LEDS_TRIGGER_BACKLIGHT`，導致 `/vendor/bin/hw/android.hardware.health-service.hisi --charger` (`minui`) 繪製 `/vendor/etc/res/images/charger/battery_scale.png` 時 `bl_level` 為 `0` 黑屏。修改 `hisi_fb_bl.c` `if (is_recovery_mode || get_pd_charge_flag())` 自動套用 `bl_default` (`1638`, ~200 nits) 點亮背光。
     - **完全關機狀態下插入充電線**：Bootloader 傳入 `normal_reset_type=BR_POWERON_CHARGE` 時不附加（並移除任何）`androidboot.mode=charger`，直接自動正常開機進 Android 系統。

---

## 四、Vendor / ODM 二進位修補、SELinux Enforcing 與 OTA 簽名架構

### 1. SELinux Enforcing 完整修復（零 `neverallow` 違規）
- **`06_build_automation/patch_vendor_image.sh`**：掛載解包後的 `vendor.img`，替換 USB `init.usb.kirin980.rc`、安裝 `init.schumann.charger_vm.rc`、在 `init.kirin980.rc` `mount_all` 後立即執行 `restorecon_recursive /splash2 /sec_storage /mnt/hisee_fs`、安裝 `3.0–500.0 nits` `displayconfig/default.xml`、刪除 `init.schumann.rc` 內壞掉的重複 `hw_charger` 服務、修正 `mediacomm@2.1-service.rc` 缺少開頭 `/`、移除 `fstab.kirin980` 違反 Android 17 `contextmount_type` 的舊版讀寫 `context=` 參數、設定 `sys.brightness.disable_gamma_conversion=true`，並為 `android.hardware.health-service.hisi`、`powerct`、`gpu_bpf_compat` 寫入正確的 `security.selinux` xattr 執行域標籤。
- **`06_build_automation/patch_vendor_selinux_cil.py`**：修補 `/vendor/etc/selinux/vendor_sepolicy.cil`、`vendor_file_contexts`、`vendor_property_contexts` 與 `vendor_hwservice_contexts`（補齊 45+ 個華為硬體節點、6 組華為自訂 HAL 雙向 HwBinder `binder_call` 規則［含 FBE `/data` 解密關鍵之 `hal_keymaster_default` -> `hal_libteec_default`］、`vendor_init` 對 `unlabeled` 原廠分區遞迴 `restorecon` 與 `fsck` 對 `teecd_blkdev` 權限、`teecd`/`libteec-2-0`/`oeminfo_nvm` 客戶端 `/proc/<pid>` 驗證權限、`hi110x_daemon`、`charger_vendor` `sysfs_framebuffer`、`hal_touchscreen`、`CameraDaemon`、`hiaiserver`、`Widevine`、四揚聲器 SmartPA 等完整 Enforcing 規則，並將無效的正則 `genfscon` 改為精確字面前綴）。
- **`06_build_automation/compile_split_sepolicy.py`**：關鍵步驟！因為 `first_stage_init` 會優先載入 `/odm/etc/selinux/precompiled_sepolicy`，本腳本會提取 `system` + 修補後 `vendor` + `odm` + `system_ext` + `product` 的全部 CIL 策略，呼叫 Ubuntu `secilc`（3.8+）通過 Android 17 全部 **5,739 條 `neverallow`** 驗證並保留 `0xc0000001` Android 核心 Netlink 旗標後，重新生成 `/odm/etc/selinux/precompiled_sepolicy` 及對應 `.sha256` 雜湊檔寫回 `odm.img`。

### 2. OTA 整包 PKCS#7 簽名與雙憑證 `recovery.img`（`06_build_automation/sign_ota_zip.py`）
- **簽名金鑰位置**：
  - 私鑰：`06_build_automation/keys/lineage_schumann_ota.key.pem`（RSA-2048）
  - 憑證：`06_build_automation/keys/lineage_schumann_ota.x509.pem`（`CN=LineageOS-Schumann`，有效期 2026–2054）
- **雙憑證無警告刷機原理**：
  1. `--prepare-rom-dir` 會解包原版 ROM 內的 `recovery.img`（`33,554,432` bytes），將 `lineage_schumann_ota.x509.pem` 注入 ramdisk 內的 `system/etc/security/otacerts.zip`（**同時保留**原作者 `Huawei-Dev` 的 `testkey.x509.pem`），重新計算 `ANDROID!` Header ID 與尾部 4096 對齊的 unsigned `AVB0` + `AVBf` descriptor，並在 `META-INF/com/google/android/updater-script` 加入 `package_extract_file("recovery.img", "/dev/block/by-name/recovery_ramdisk");`。
  2. `--sign-zip` 會對整個 `.zip`（不含 EOCD 結尾 `comment_len` 2 bytes）計算 SHA-256，生成相容 Android Recovery BoringSSL `d2i_PKCS7` 的 PKCS#7 v1 `SignedData` DER 簽名（無 CMS `signedAttributes`）與 6-byte `0xff 0xff` Android OTA Footer 寫入 ZIP EOCD Comment，並用 OpenSSL 自動反向驗簽確認。
  3. 平板只要刷過一次 Run `#16`（或更新版）的完整包（或先 `fastboot flash recovery_ramdisk recovery.img`），之後每次在 Lineage Recovery 刷入本專案完整包或原作者 ROM 包都會 100% 自動通過簽名校驗，不再跳出未簽名警告。

---

## 五、常用功能調整與 ADB 偵錯指令速查

1. **切換「關螢幕休眠時是否保持 Wi-Fi 連線」**（預設為 `1` / `Y` 永久保持連線）：
   ```bash
   # 改為關螢幕休眠自動斷開 Wi-Fi 省電（重開機亦永久生效）：
   adb shell su -c "setprop persist.vendor.wifi.keep_on_in_sleep 0"
   # 改回關螢幕休眠永遠保持 Wi-Fi 連線（預設值）：
   adb shell su -c "setprop persist.vendor.wifi.keep_on_in_sleep 1"
   # 查看目前核心生效狀態（Y = 保持連線，N = 休眠斷線）：
   adb shell cat /sys/module/wifi_1103/parameters/keep_wifi_on_in_sleep
   ```
2. **確認 SELinux Enforcing 與螢幕 DTO / 背光狀態**：
   ```bash
   adb shell getenforce
   # 應輸出：Enforcing
   adb shell cat /sys/class/graphics/fb0/lcd_model
   adb shell cat /sys/class/leds/lcd_backlight0/brightness
   adb shell cat /sys/class/leds/lcd_backlight0/max_brightness
   ```
3. **單獨在 Bootloader Fastboot 刷入核心或雙憑證 Recovery**：
   ```bash
   # 華為 Kirin 980 Bootloader Fastboot 分區名稱為 kernel 與 recovery_ramdisk（不是 boot / recovery）：
   fastboot flash kernel kernel_schumann_enforcing.img
   fastboot flash recovery_ramdisk recovery.img
   ```

---

## 六、關鍵檔案索引

- `.github/workflows/build_schumann_kernel.yml` — 雲端編譯、重打包、整包簽名與 GitHub Release 自動發佈工作流
- `.github/workflows/verify_patches.yml` — 每次 Push 自動驗證 Shell/Python 語法、LF 換行符、`secilc 3.8+` 與 `0001..0009` 核心補丁套用及 `scm_w09_va.dtb` 編譯
- `02_kernel_huawei_kirin980/0001..0009-*.patch` — Kirin 980 (`android@17`) 9 個核心補丁
- `03_device_huawei_schumann/overrides/displayconfig/default.xml` — Schumann 原廠 `3.0–500.0 nits` 螢幕亮度曲線設定
- `03_device_huawei_schumann/overrides/rootdir/etc/init.schumann.charger_vm.rc` — 離線充電、分區 `restorecon` 與 `persist.vendor.wifi.keep_on_in_sleep` 屬性連動腳本
- `06_build_automation/build_kernel_uniloader.sh` — 核心交叉編譯與 `kernel_schumann_enforcing.img` 打包腳本（現已改為原生直接 `Image.gz` 模式，不使用 `uniLoader`）
- `06_build_automation/repack_full_rom_zip.sh` — 原版 ROM 解包、`vendor`/`odm` 修補、`secilc` 預編譯策略重編、Brotli `.new.dat.br` 封裝與呼叫 `sign_ota_zip.py` 整包簽名腳本
- `06_build_automation/patch_vendor_image.sh` — `vendor.img` 掛載修補腳本
- `06_build_automation/patch_vendor_selinux_cil.py` — `/vendor/etc/selinux` Enforcing CIL 與 Contexts 修補器
- `06_build_automation/compile_split_sepolicy.py` — 跨分區 `secilc` 預編譯 SELinux 策略編譯驗證器
- `06_build_automation/sign_ota_zip.py` — `recovery.img` 雙憑證注入與 Android Whole-File PKCS#7 OTA ZIP 簽名工具
- `06_build_automation/kernel_img_tool.py` — 華為 `ANDROID!` v0 + `AVB0`/`AVBf` 4096 對齊鏡像解包/打包工具
- `06_build_automation/sdat_tool.py` — Android Sparse `.transfer.list` / `.new.dat.br` 雙向轉換工具
- `06_build_automation/git_push_and_build.py` & `git_push_and_build.bat` — Windows 一鍵推送與觸發雲端編譯工具

---

## 七、開發約束與防踩坑守則（後續開發與 AI 必讀）

1. **預設採用 SELinux Permissive（寬容模式）與精簡雙檔產出**：由於原版 `Huawei-Dev` Android 17 基底 ROM 運行於 Linux 4.14 + EMUI 9.1 vendor blobs，Android 17 `system` 分割區的硬性 `neverallow` 禁止 `vendor_init` 寫入 `/sys/module/hisi_nve/parameters/nve`（導致 `wait /dev/nve0` 卡在第一屏）並禁止 `/vendor/bin/gpu_bpf_compat` 寫入 `/sys/fs/bpf/map_gpuMem_gpu_mem_total_map`，在不重編整個 AOSP `system` 的前提下必須採用寬容模式（`full_rom_permissive`）。打包與 GitHub Release 預設**只生成並上傳兩個檔案**——`kernel_schumann_permissive.img` 與 `lineage-24.0-schumann-PERMISSIVE-FIXED.zip`，不額外輸出 `boot_*.img` 副本、`vendor_fixed.img`、`odm_fixed.img` 或 `SHA256SUMS.txt`。
2. **嚴禁加回 `uniLoader`**：`SCM-W09` 4 GB RAM + BOE DVT2 面板包上 `uniLoader` 會觸發 `-FDT_ERR_BADSTATE` `HANG()` 不開機，必須維持原生 `Image.gz` + `.builtin_custom_dtb`。
3. **強制模式必須同步重編 `/odm/etc/selinux/precompiled_sepolicy`**：任何新增的 SELinux 規則除了寫進 `patch_vendor_selinux_cil.py`，都必須經過 `compile_split_sepolicy.py` 以 `secilc`（3.8+）驗證 0 `neverallow` 衝突並更新 `odm` 預編譯策略，否則開機不會生效。
4. **沿用同一組 OTA 簽名金鑰**：請勿隨意重新生成或更換 `06_build_automation/keys/lineage_schumann_ota.key.pem` 與 `.x509.pem`，保持同一把金鑰才能讓已刷入雙憑證 Recovery 的平板後續無限次免警告直刷升級。
5. **全倉庫強制 LF (`\n`) 換行符**：所有 `.patch`、`.sh`、`.py`、`.rc`、`.cil`、`.te`、`.yml`、`.md` 必須維持 Unix `LF` 換行符（在 Windows 寫檔時務必指定 `newline="\n"`），否則 Linux `git apply` 或 Android `init` 解析 `.rc` 會失敗。
6. **核心補丁命名順序**：新增核心補丁請依序命名為 `02_kernel_huawei_kirin980/0010-*.patch`，推送後務必確認 GitHub Actions 的 `Verify Patches & Build Scripts` 綠燈通過。
