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

### 3. 螢幕亮度調整失靈修復 (`RT8555` / `LP8556` / `hisi_blpwm`)
- 修復 `rt8555_probe()` 與 `lp8556_probe()` 將 I2C 測試讀值寫入 `&g_bl_info.reg[0]` 導致覆蓋 DTS `rt8555_control_mode = <0xc3>`（退回 PWM 模式導致 I2C 調光失效）的致命 Bug；消除關屏 `!g_init_status` 時的 I2C 寫入報錯；補齊 `hisi_blpwm_set_bl()` 的 `get_backlight_level()` 精度換算與防下溢保護。

### 4. 指紋待機 0% CPU 假中斷風暴硬體遮罩、Hi1103 Wi-Fi 省電、USB MTP 與關機充電動畫
- [`0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch`](02_kernel_huawei_kirin980/0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch)：修正 `f_mtp` Microsoft OS Descriptor `if_id` 綁定、`64 KiB` bulk buffer，並對 `drivers/usb/gadget/hw_controlrequest_handle.c` 未知請求日誌限流。
- [`0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch`](02_kernel_huawei_kirin980/0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch)：待機期間偵測到 FPC 指紋假中斷風暴時直接於 GIC 硬體層遮罩 IRQ（0% 待機 CPU、0 次 TEE 喚醒），亮屏時自動恢復。
- [`0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch`](02_kernel_huawei_kirin980/0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch)：相容 64-bit AOSP `android_wifi_priv_cmd` ABI 使 `SETSUSPENDMODE 1` / `RXFILTER` 生效，縮短待機 wakelock。
- [`0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch`](02_kernel_huawei_kirin980/0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch)：預設 `FB_ACTIVATE_NOW` 修復 AOSP `minui` 關機充電畫面凍結。

---

## 三、如何一鍵推送並雲端編譯 `boot`（系統與 `vendor` 已正常時只需單刷 `boot`）

### 1. 在 Windows 一鍵登入 GitHub 帳號推送並觸發雲端編譯
直接雙擊執行 [`git_push_and_build.bat`](git_push_and_build.bat)（已整合官方 Git for Windows 帳號登入視窗與 GitHub CLI）：
1. 若尚未登入，會自動彈出官方 GitHub 登入視窗，直接登入帳號即可將修正推送至 `https://github.com/loveelysia5291/hw-lineageos`。
2. 推送後會顯示編譯選單供您選擇：
   - **`[1] boot_only`（單獨編譯 `boot` 核心映像）**：當平板上的 `system` 與 `vendor` 已正常時選此項，跳過 1.6 GB 整包重壓縮，**約 6 分鐘**快速產出 `boot_schumann_permissive.img`！
   - **`[2] full_rom`（編譯完整刷機全包）**：同時編譯 `boot`、修補 `vendor_fixed.img` 並打包完整 `lineage-24.0-schumann-FIXED.zip`（約 15 分鐘）。
   - 亦可在 GitHub Repo 的 **Actions -> Build Schumann (SCM-W09) Patched Firmware -> Run workflow** 下拉選單直接切換 `boot_only` 或 `full_rom`。

### 2. 刷入 `boot`（Recovery 或 Fastboot 皆可）
從 GitHub Releases 下載 `boot_schumann_permissive.img`（與 `kernel_schumann_permissive.img` 內容相同）：
- **TWRP / Lineage Recovery：** 選擇 **Install Image** -> 選取 `boot_schumann_permissive.img` -> 勾選 **Boot** 分區刷入 -> Reboot System。
- **華為 Fastboot 模式：**
  ```bash
  fastboot flash kernel boot_schumann_permissive.img
  fastboot reboot
  ```
  > 若處於 Recovery 的 `fastbootd` 模式，分區名稱為 `boot`：`fastboot flash boot boot_schumann_permissive.img`。

---

## 四、目錄結構

- [`01_system_zygote/`](01_system_zygote/) — 可選的 Android 17 Rust `zygote` 靜默防護修補
- [`02_kernel_huawei_kirin980/`](02_kernel_huawei_kirin980/) — `Huawei-Dev/android_kernel_huawei_kirin980` (`android@17`) 6 個零偏移核心修補 (`0001`..`0006`)
- [`03_device_huawei_schumann/`](03_device_huawei_schumann/) — `device/huawei/schumann` (`kirin980`) 配置覆寫與 `hi3660` 參考 patch
- [`04_sepolicy/`](04_sepolicy/) — 通過 AOSP `neverallow` 檢查的完整 SELinux Enforcing 策略集
- [`06_build_automation/`](06_build_automation/) — 跨平台 `kernel_img_tool.py`、`build_kernel_uniloader.sh`、`patch_vendor_image.sh`、`repack_full_rom_zip.sh`、`github_cloud_builder.py`
- [`.github/workflows/build_schumann_kernel.yml`](.github/workflows/build_schumann_kernel.yml) — GitHub Actions 雲端自動編譯工作流
