# Huawei MediaPad M6 10.8 LineageOS 24 (Android 17) Fix

針對 XDA [ROM][A17][UNOFFICIAL] LineageOS 24 Huawei MediaPad M6 (SCM-W09)` (24.0-20261206-RELEASE-schumann)


---

## 一、修復內容總覽

### 1. Chrome / WebView 搜尋崩潰 — LineageOS 24 官方上游修復
合併 LineageOS 24 官方 Gerrit 508795 (UPSTREAM: capabilities: Introduce CAP_CHECKPOINT_RESTORE)，補齊 `CAP_CHECKPOINT_RESTORE = 40 與 SELinux `COMMON_CAP2_PERMS "checkpoint_restore"。

### 2. 修復工程面板顯示問題
上游將lcd_panel_type寫死"inx-nt35523-10p7-1600p-video" 且將 lcd_kit_scm_boedvt2_nt35523_10p7 設為 disabled，而 arch/arm64/kernel/setup.c 的 `setup_machine_fdt_try_builtin() 只從華為 Bootloader FDT 複製了 /chosen，未同步 Bootloader 偵測到的實體螢幕型號。
修復:
  1. 在builtin_custom_dtb.S 預留 32 KiB FDT 緩衝空間 (.space 32768)，確保 fdt_open_into() / fdt_setprop() 絕不因空間不足失敗。
  2. 在 setup.c 新增非阻斷式 builtin_dtb_sync_bootloader_panel()，於 early_init_dt_scan() 前自動讀取華為 Bootloader FDT 的實際面板（BOE DVT2 或 INX），動態切換 /huawei,lcd_config 對應節點 status = "ok"` 與 `/huawei,lcd_panel/lcd_panel_type；並於 `BR_POWERON_CHARGE 時自動轉換 `androidboot.mode=charger。
  3. 在 lcd_kit_disp.c 保留 lcd_kit_ensure_panel_device() 雙重保險。

### 3. 適配原廠亮度調整
- **I2C 調光失靈修復（`0006`）：** 修復 `rt8555_probe()` 與 `lp8556_probe()` 將 I2C 測試讀值寫入 `&g_bl_info.reg[0]` 導致覆蓋 DTS `rt8555_control_mode = <0xc3>`（退回 PWM 模式導致 I2C 調光失效）的致命 Bug；消除關屏 `!g_init_status` 時的 I2C 寫入報錯。

### 4.移植原廠色彩
- 直接提取華為原廠 /odm/etc/display/effect/displayengine/engine_gmp_BOEDVT2_NT35523_10p7_VIDEO_TFT_1600_x_2560.xml 的校準表，與原廠 DTO acm 屬性寫入 scm_boedvt2_nt35523_10p7_1600p_video.h 及 lcd_kit_effect.h，並於開機與每次喚醒時自動寫入雙 A/B 緩衝區並開啟 GMP_EN = 1。

### 5. 指紋待機耗電、USB MTP 與關機充電動畫

### 6. SELinux Enforcing（強制模式）
---

