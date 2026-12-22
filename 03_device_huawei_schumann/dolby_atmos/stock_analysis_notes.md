# 原廠檔案分析筆記（2026-12-21）

來源：`G:\ddd\`（KERNEL.img / DTO.img / DTS.img / FW_HIFI.img / odm.img / SUPER.img / UPDATE.APP / DNA_WIN_230526）

## 1. KERNEL.img（原廠 EMUI kernel）
- 格式：Huawei boot header（`fw_kernel` @0x18）+ `ANDROID!` boot image @0x1000；kernel = gzip @0x1800。
- 解壓後為 56,254,152 bytes ARM64 Image（fileoff→VA 偏移 = `0xffffff8008080000`）。
- 已用 vmlinux-to-elf 重建 `stock_vmlinux.elf`（197,532 個 kallsyms 符號），可反組譯。
- 關鍵函式位址（stock）：
  - `hifi_misc_ioctl.cfi`  0xffffff80091fc690（AUDIO_EFFECT_PARAMS / SMARTPA_PARAMS 分支內聯在此）
  - `hifi_dsp_get_input_param` 0xffffff80091ff6c4
  - `hifi_misc_msg_info` 0xffffff80091ffaf8
  - `hifi_misc_open / release / mmap` 0xffffff80091ff4fc / 0x91ff554 / 0x91ff264
- `hifi_misc_msg_info` 只是「msg id → 名稱字串」的 log 查表函式：
  - 表 `msg_info` @0xffffff800a2d26d8，共 0x32=50 項、每項 16 bytes，ID 0xdd36…0xdf0a。
  - **原廠同一張表也沒有 0xdd9a / 0xdd9b** → 裝置 log 的 `Not defined msg id: 0xdd9a/0xdd9b` 只是名稱查不到（log 警告），不等於訊息被丟棄。
  - 更正先前「kernel 拒收 0xdd9a/0xdd9b」的結論。
- device dmesg 實測：`HIFI_MISC_IOCTL_SMARTPA_PARAMS` → `ID_AP_HIFI_REQUEST_GET_PARA_CMD` / `_CNF` 正常往返；
  smartpakit 對 4 顆 tfa9874 的 I2C 寫入 ret=0（成功）。
  （`smartpakit_is_param_valid: argument invalid, param num 0` 出現在另一段 probe 取參數時，與上述成功寫入並存。）
- 尚未完成：追 `HIFI_MISC_IOCTL_AUDIO_EFFECT_PARAMS`（hifi_dsp_write_audio_effect_param）
  把 payload 怎麼送進 DSP（訊息格式、演算法欄位），確認 Hi6405 端原廠調音是否真的套用。

## 2. odm.img / SUPER.img
- `G:\ddd\odm.img`：234,881,024 bytes，**全為 0x00**。
- `SUPER.img`：Android sparse（magic 0xed26ff3a, blk 4096, raw 5,788,139,520），LP metadata @raw 0x3000：
  - system (2.34 GB), hw_product (2.13 GB), cust (92 MB), vendor (987 MB), odm (224 MB, extent sector 10846208 × 458752)
  - 但 odm 那區塊在 sparse 裡是 DONT_CARE（解出來全 0）→ SUPER.img 也沒有 odm 內容。
- `DNA_WIN_230526\DNA_1\system\odm` 只有空目錄佔位。
- 裝置 live `/odm` 目前仍是原廠內容（先前已直接從裝置拉過 dax-default.xml / dax_sqlite3.db / dolby_SCM_normal.xml / libdapparamstorage.so / vendor.huawei.hardware.dolby.dms@1.0.so）。
- 若一定要 UPDATE.APP 裡的 odm，需要另寫 Huawei UPDATE.APP 解析（尚未做）。

## 3. FW_HIFI.img
- 8,451,264 bytes，Huawei header 名稱 `fw_hifi`，內容是加密/簽章區塊（每 ~700 bytes 出現 "fw_hifi" 標記），無法直接解開。
- 裝置 `/vendor/firmware/` 有 hifi_6405_smart4pa_in_sochifi.img（247664 / hisi 217088）等多個 hifi_6405 韌體。

## 4. DNA_1\system\system\priv-app\Settings（原廠 Settings.apk 132 MB）
- classes.dex 內含：`com.android.settings.hwsound.DolbyEffectSettingController`、
  `com.android.settings.hwsound.DolbyMobileSettingController`，
  字串：`com.huawei.imedia.dolby.DolbyActivity`、`com.huawei.android.globaldolbyeffect.GlobalDolbyEffectActivity`、
  `ro.config.dolby_dap`、`supportDolbyEffect`、`hw_dolby`。
- → 原廠 Settings 只是 Dolby 設定入口；真正的杜比 UI/控制是 `com.huawei.imedia.dolby`（HwDolby APK）。
- 尚未仔細反編譯 controller 看它送了哪些 intent/extra。

## 5. 本輪新工具/產物（agent workspace）
- `stock_Image`（原廠 kernel 解壓 Image）、`stock_vmlinux.elf`（含 kallsyms）
- `kdis.py`（capstone 反組譯 + 符號/字串註解）、`lp_sparse.py`（Android sparse 讀取）、`lp2.py`（LP metadata 解析）
- `stockset/classes.dex`, `classes2.dex`（原廠 Settings 解出的 dex）