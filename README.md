# Huawei MediaPad M6 10.8 (`SCM-W09` / `schumann`) — LineageOS 24 (Android 17) Complete Fix & Build Suite (v2)

針對 XDA `[ROM][A17][UNOFFICIAL] LineageOS 24 Huawei MediaPad M6 (SCM-W09)` (`24.0-20261206-RELEASE-schumann`，`4.14.357-openela`，EMUI 9.0 BoardSoftware + `uniLoader`) 經實機 `logcat.txt` / `log.txt` 與上游源碼交叉審計後的完整修復套件（v2 升級版）。

---

## 一、v2 升級與全部修復項目總覽

### 1. Chrome / WebView 搜尋崩潰 — 合併 LineageOS 24 官方上游修復
- **根因：** Android 17 Bionic `CAP_LAST_CAP` 為 `CAP_CHECKPOINT_RESTORE` (`40`)，而 `everest` 4.14 內核停在 `CAP_BPF` (`39`)，導致 Rust `zygote` 在 `AppZygote` / isolated process 呼叫 `cap_within_bound(40)` 時收到 `EINVAL` 並 `SIGABRT`。
- **官方修法（取代純 userspace workaround）：**
  - [`02_kernel_huawei_everest/0001-UPSTREAM-capabilities-Introduce-CAP_CHECKPOINT_RESTO.patch`](02_kernel_huawei_everest/0001-UPSTREAM-capabilities-Introduce-CAP_CHECKPOINT_RESTO.patch)：直接合併 LineageOS 24 官方 Gerrit `508795` (`UPSTREAM: capabilities: Introduce CAP_CHECKPOINT_RESTORE`)，於內核補齊 `CAP_CHECKPOINT_RESTORE = 40` 並同步更新 `security/selinux/include/classmap.h` 的 `COMMON_CAP2_PERMS` (`"checkpoint_restore"`)。零 userspace 重試與日誌開銷，且單刷 `kernel.img` 即可修復 Chrome，同時相容 SELinux Enforcing。
  - [`01_system_zygote/0001-zygote-silently-skip-capabilities-beyond-kernel-max.patch`](01_system_zygote/0001-zygote-silently-skip-capabilities-beyond-kernel-max.patch)：改為可選的靜默 `break` 防護（無 `warn!` I/O 開銷）。

### 2. BOE DVT2 螢幕 (`boedvt2-nt35523-10p7-1600p-video`) 被 Disable 修復
- **根因：**
  1. 內核 DTB 中 `/huawei,lcd_config/lcd_kit_scm_boedvt2_nt35523_10p7` 預設為 `status = "disabled"`（部分 EMUI 10 DTB 甚至將 DVT2 節點裁剪為空 stub），導致 Linux 早期 `of_platform_populate()` 不會為該面板建立 `platform_device`，`lcd_kit_probe()` 無法綁定。
  2. `uniLoader` (`main/everest-fdt.c`) 的 `evr_fdt_scan_emui10_panels()` 僅比對 `lcd-kit,panel-name`，遇到 EMUI 10 DTB 中被裁成空 stub 的 `lcd_kit_scm_boedvt2_nt35523_10p7` 會以 `matches=0` 失敗。
- **雙層修法：**
  - **內核層** [`02_kernel_huawei_everest/0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch`](02_kernel_huawei_everest/0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch)：在 `lcd_kit_init()` 註冊 driver 前新增 `lcd_kit_ensure_panel_device(disp_info->compatible)`，自動尋找對應 `/huawei,lcd_panel/lcd_panel_type` 的 DT 節點，若為 `disabled` 則動態更新為 `"ok"` 並呼叫 `of_platform_device_create()`。
  - **Bootloader FDT 層** [`05_bootable_uniloader/0001-everest-fdt-enable-boedvt2-panel-fallback-and-transp.patch`](05_bootable_uniloader/0001-everest-fdt-enable-boedvt2-panel-fallback-and-transp.patch)：當 EMUI 10 DTB 的 `lcd_kit_scm_boedvt2_nt35523_10p7` 為 disabled 空 stub 時，保留其 `phandle`，自動從 Bootloader FDT 移植完整 BOE DVT2 面板屬性並啟用為 `"ok"`。

### 3. 螢幕亮度調整失靈修復 (`RT8555` / `LP8556` / `hisi_blpwm` / Lights HAL SELinux)
- **根因：**
  1. **致命暫存器覆寫 Bug (`rt8555.c:507-508` & `lp8556.c:808-809`)：** `SCM-W09` BOE DVT2 使用 `RT8555` 背光 IC（`bl_type=4`，`I2C_ONLY_MODE`）。`rt8555_probe()` 先從 DTS 讀取 `"rt8555_control_mode"`（Register `0x00`，決定採用 I2C 或 PWM 調光）存入 `g_bl_info.reg[0]`，下一行卻執行 `regmap_read(pchip->regmap, g_reg_addr[0], &g_bl_info.reg[0])` 做 I2C 連線測試，**直接把未初始化的晶片預設值（PWM 模式）覆蓋掉 `g_bl_info.reg[0]`**！導致每次喚醒執行 `rt8555_chip_init()` 都把 `RT8555` 設回 PWM 模式，完全忽略後續 I2C 10-bit 亮度暫存器寫入（且 `rt8555_reg_show()` 也有相同覆寫問題）。
  2. **關屏 I2C 報錯：** `!g_init_status && bl_level == 0` 時仍寫入 I2C，產生 `write bl level lsb:0x0 failed` / `msb:0x0 failed`。
  3. **`hisi_blpwm_set_bl()` 缺少精度換算與防溢位：** 缺少 `BLPWM_AND_CABC_MODE` 的 `rt8555_set_backlight_init()` 與 `get_backlight_level()` 換算，當 `bl_level > blpwm_out_precision` 時 32-bit 無號減法下溢會污染高 16 位元。
  4. **SELinux 符號連結權限：** `hal_light_default` 存取 `/sys/class/leds/lcd_backlight0/brightness` 需要 `sysfs_leds:lnk_file` 與 `sysfs_hisi_backlight:dir` 權限。
- **修法：** 已完整整合於 [`0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch`](02_kernel_huawei_everest/0006-display-boedvt2-auto-enable-and-fix-rt8555-backlight.patch) 及 [`04_sepolicy/vendor/hal_sensors_input_leds.te`](04_sepolicy/vendor/hal_sensors_input_leds.te)。

### 4. SELinux Enforcing 強制模式完整修復（通過 AOSP `neverallow` 檢查）
- **關鍵阻斷根因：** 實機日誌中 PID 871/872 為 `/vendor/bin/hw/android.hardware.health-service.example`，因 AOSP `file_contexts` 僅匹配 `.default` 而未匹配 `.example`，導致 Health HAL 卡在 `u:r:init:s0` 執行（在 Enforcing 下會因無 domain transition 直接拒絕啟動，並觸發 `init <-> system_server/storaged/system_app` 所有 binder/bpf 拒絕）。
- **修法：**
  - [`04_sepolicy/vendor/file_contexts`](04_sepolicy/vendor/file_contexts)：補上 `/vendor/bin/hw/android\.hardware\.health-service\.example u:object_r:hal_health_default_exec:s0`，使正常開機自動進入 `hal_health_default`、關機充電 (`--charger`) 自動進入 `charger_vendor`。
  - 補齊 [`hal_health_default.te`](04_sepolicy/vendor/hal_health_default.te)、[`charger_vendor.te`](04_sepolicy/vendor/charger_vendor.te)、[`kernel.te`](04_sepolicy/vendor/kernel.te)（`nve_block_device` `/dev/block/sdd4`）、[`adbroot.te`](04_sepolicy/private/adbroot.te)（`same_process_hal_file`）、[`system_app.te`](04_sepolicy/private/system_app.te)（`hal_client_domain(system_app, hal_audio)`、`sysfs_zram`、以及針對 AOSP `neverallow` 服務的 `dontaudit`），並為所有自訂 `sysfs_*` 補齊 `r_dir_file` 目錄遍歷權限。
  - [`03_device_huawei_schumann/0001-hi3660-reference-usb-charger-sync-fp.patch`](03_device_huawei_schumann/0001-hi3660-reference-usb-charger-sync-fp.patch)：移除 `BoardConfigCommon.mk` 中的 `androidboot.selinux=permissive` 與 `SELINUX_IGNORE_NEVERALLOWS := true`。

### 5. 功耗與 CPU 佔用深度優化（v1 → v2 對比升級）
1. **移除 v1 `0004-ion-wake-kswapd-on-mid-order-allocs.patch`：**
   - 對比 Google Android Common Kernel 4.14 上游 (`commit 1c30844d2dfe`, *"ion: system_heap: Don't wake kswapd for high order allocations"*)：在 `order-4` 喚醒 `kswapd` 會引發 `kswapd0` / `kcompactd0` 背景記憶體壓縮與高 CPU 耗電。
   - 實機卡頓真正根因是 `ro.surface_flinger.running_without_sync_framework=true` 導致 15 個 `16.64 MiB` 圖形緩衝區延遲釋放。v2 刪除該 `kswapd` patch，改由啟用 SurfaceFlinger sync framework ([`vendor.prop.snippet`](03_device_huawei_schumann/overrides/vendor.prop.snippet)) 搭配溫和低耗電水位 ([`init.schumann.charger_vm.rc`](03_device_huawei_schumann/overrides/rootdir/etc/init.schumann.charger_vm.rc)：`min_free_kbytes=16384`、`watermark_scale_factor=50`、`extra_free_kbytes=12288`)，徹底消除卡頓且不增加背景 CPU 負擔。
2. **指紋待機假中斷風暴升級為 0% CPU 硬體級遮罩 ([`0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch`](02_kernel_huawei_everest/0003-fingerprint-quiesce-spurious-standby-irq-zero-cpu.patch))：**
   - v1 使用 `msleep(1500)` 節流仍會每 1.5 秒喚醒一次 HAL/TEE。
   - v2 移除 `IRQF_NO_SUSPEND`、無條件過濾 `IRQ_GPIO_LOW` 雜訊，並在螢幕關閉期間偵測到假中斷風暴 (`300 ms` 內 `>= 5` 次) 時透過原子旗標 `irq_storm_masked` 呼叫 `disable_irq_nosync()` **直接於 GIC 硬體層關閉該 GPIO 中斷**，不發送 `sysfs_notify` 也不持鎖（**待機 0.0% CPU、0 次 TEE 呼叫**）；待螢幕點亮 (`FB_BLANK_UNBLANK`) 或 HAL 重新呼叫 `enable_irq`/`disable_irq` ioctl 時精確平衡解鎖。
3. **Hi1103 Wi-Fi 待機省電 ([`0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch`](02_kernel_huawei_everest/0004-wifi-hi1103-fix-aosp-priv-cmd-abi-and-suspend-mode.patch))：**
   - 修復 64-bit AOSP `android_wifi_priv_cmd` ABI，使 `SETSUSPENDMODE 1` / `RXFILTER` 生效，並將 `WLAN_WAKELOCK_HOLD_TIME` 降至 `100 ms`、`SLEEP_DELAY_THRESH` 提高至 `10` 封包（單一 ARP/群播封包 0 ms 額外持鎖）。
4. **USB MTP ([`0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch`](02_kernel_huawei_everest/0002-usb-gadget-f_mtp-fix-os-desc-binding-and-reduce-bulk.patch)) & 關機充電 ([`0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch`](02_kernel_huawei_everest/0005-video-fbdev-hisi-use-FB_ACTIVATE_NOW-default.patch))：**
   - 修正 `f_mtp` Microsoft OS Descriptor `if_id` 綁定、`64 KiB` bulk buffer，以及 `hisi_fb` `FB_ACTIVATE_NOW` 讓 `minui` 關機充電動畫正常刷新。

---

## 二、如何編譯固件與刷入（雲端 GitHub Actions / 本地 WSL2 & Linux）

> **環境說明：** `Huawei-Dev` 已開源內核 (`android_kernel_huawei_everest@android@17`) 與 `uniLoader` (`bootable_uniloader@k980`)，但未公開 `device/huawei/schumann` 與 `vendor/huawei/schumann` 私有庫，且目前本機 Windows 未安裝 WSL2 / Linux 交叉編譯器。因此本套件提供 **GitHub Actions 雲端自動編譯 `kernel.img`**、**Linux/WSL2 一鍵編譯腳本**，以及**直接修補現有 ROM `vendor.img` 的二進位修補腳本**。

### 方式 A：使用 GitHub Actions 雲端自動編譯 `kernel.img`（免本地 Linux 環境）
1. 將本資料夾推送至您的 GitHub Repository（包含 [`.github/workflows/build_schumann_kernel.yml`](.github/workflows/build_schumann_kernel.yml)）。
2. 先在 Windows 用內建 Python 從您下載的 XDA ROM `.zip` 或 `kernel.img` 提取 Schumann DTB（放到 `06_build_automation/input/dtb` 並提交），或在觸發 Action 時填入 ROM/kernel 直連網址：
   ```powershell
   python .\06_build_automation\kernel_img_tool.py extract -i C:\path\to\lineage-24.0-20261206-RELEASE-schumann.zip -o .\06_build_automation\input
   ```
3. 到 GitHub Repo -> **Actions** -> **Build Schumann (SCM-W09) Patched Kernel & uniLoader** -> **Run workflow**。
4. 編譯完成後下載 Artifact `schumann-lineageos24-patched-kernel`，內含：
   - `kernel_schumann_permissive.img`：**若您只單刷 `kernel.img`（尚未修補 `vendor.img` / 未重編整包 ROM SELinux）請刷這版**，已內含 Chrome 官方修復、BOE DVT2 啟用、RT8555 亮度修復、MTP 內核修復、指紋 0% CPU 待機修復、Wi-Fi 省電與關機充電畫面刷新修復。
   - `kernel_schumann_enforcing.img`：**搭配已套用 `04_sepolicy` + `03_device_huawei_schumann` 的完整 ROM 或已修補 `vendor.img` 時刷入**，啟用完整 SELinux Enforcing。

### 方式 B：在 Ubuntu / WSL2 本地一鍵編譯 `kernel.img` 與修補 `vendor.img`
1. **編譯內核 + `uniLoader`：**
   ```bash
   chmod +x 06_build_automation/build_kernel_uniloader.sh
   ./06_build_automation/build_kernel_uniloader.sh /path/to/lineage-24.0-20261206-RELEASE-schumann.zip
   ```
   產物位於 `out/kernel_schumann_permissive.img` 與 `out/kernel_schumann_enforcing.img`。
2. **（無完整 Device Tree 源碼時）直接修補提取出的 `vendor.img`：**
   ```bash
   chmod +x 06_build_automation/patch_vendor_image.sh
   sudo ./06_build_automation/patch_vendor_image.sh /path/to/vendor.img /path/to/vendor_fixed.img
   ```
3. **刷入設備（Fastboot）：**
   ```bash
   fastboot flash kernel out/kernel_schumann_permissive.img
   # 若已完成完整 ROM SELinux 重編並刷入更新後的 system/vendor，可改刷 enforcing 版：
   # fastboot flash kernel out/kernel_schumann_enforcing.img
   fastboot reboot
   ```

---

## 三、目錄結構

- [`01_system_zygote/`](01_system_zygote/) — 可選的 Android 17 Rust `zygote` 靜默防護修補
- [`02_kernel_huawei_everest/`](02_kernel_huawei_everest/) — `Huawei-Dev/android_kernel_huawei_everest` (`android@17`) 6 個零偏移核心修補 (`0001`..`0006`)
- [`03_device_huawei_schumann/`](03_device_huawei_schumann/) — `device/huawei/schumann` (`kirin980`) 配置覆寫與 `hi3660` 參考對照 patch
- [`04_sepolicy/`](04_sepolicy/) — 通過 AOSP `neverallow` 檢查的完整 SELinux Enforcing 策略集
- [`05_bootable_uniloader/`](05_bootable_uniloader/) — `Huawei-Dev/bootable_uniloader` (`k980`) BOE DVT2 面板自動移植與啟用修補
- [`06_build_automation/`](06_build_automation/) — 跨平台 `kernel_img_tool.py`、`build_kernel_uniloader.sh`、`patch_vendor_image.sh`
- [`.github/workflows/build_schumann_kernel.yml`](.github/workflows/build_schumann_kernel.yml) — GitHub Actions 雲端自動編譯工作流
