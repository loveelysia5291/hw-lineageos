/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.os.Build;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

public final class DolbyController {
    private static final String TAG = "SchumannDolby";
    public static final String ACTION_STATE_CHANGED = "org.lineageos.schumann.dolby.STATE_CHANGED";
    public static final String ACTION_SYNC_REQUEST = "org.lineageos.schumann.dolby.SYNC_REQUEST";

    /* UI profile constants -> DsManager profile IDs: 0=Dynamic(智慧), 1=Movie(電影院), 2=Music(音樂) */
    public static final int PROFILE_SMART = 1;
    public static final int PROFILE_MOVIE = 2;
    public static final int PROFILE_MUSIC = 3;

    /* Stock EMUI 10 GraphicPrefence UI indices (0=開闊, 1=豐富, 2=飽滿, 3=關閉) */
    public static final int IEQ_OPEN = 0;
    public static final int IEQ_RICH = 1;
    public static final int IEQ_FOCUSED = 2;
    public static final int IEQ_OFF = 3;

    /* Stock EMUI 10 VerSeekbarsPreference range: 0..240, center=120 -> -12.0..+12.0 dB (0.1 dB/step) */
    public static final int EQ_BAND_COUNT = 10;
    public static final int EQ_DAP_BAND_COUNT = 20;
    public static final int EQ_PROGRESS_MIN = 0;
    public static final int EQ_PROGRESS_CENTER = 120;
    public static final int EQ_PROGRESS_MAX = 240;
    public static final float EQ_DB_STEP = 0.1f;
    public static final String[] EQ_BAND_LABELS = {
            "31", "63", "125", "250", "500", "1K", "2K", "4K", "8K", "16K"
    };

    public static final int ROUTE_SPEAKER = 0;
    public static final int ROUTE_HEADPHONE = 3;
    public static final int ROUTE_BLUETOOTH = 4;
    public static final int ROUTE_USB = 5;

    private static final int DMS_PROFILE_DYNAMIC = 0;
    private static final int DMS_PROFILE_MOVIE = 1;
    private static final int DMS_PROFILE_MUSIC = 2;

    private static final UUID EFFECT_TYPE_DAP =
            UUID.fromString("46d279d9-9be7-453d-9d7c-ef937f675587");
    private static final UUID EFFECT_UUID_DAP =
            UUID.fromString("9d4921da-8225-4f29-aefa-39537a04bcaa");

    /* Exact libswdap.so EffectContext::setParam jump-table command IDs (0x033ea8) */
    private static final int EFFECT_PARAM_SET_SELECTED_TUNING_DEVICE = 0x04;
    private static final int EFFECT_PARAM_SET_DAP_PARAM = 0x05;
    private static final int EFFECT_PARAM_SET_BYPASS = 0x12;
    private static final int EFFECT_PARAM_SET_ROTATION_ANGLE = 0x21;

    /* Exact libdlbdsservice.so DolbyManagerService::parseAndSendParam opcodes (0x05b788) */
    private static final int DMS_OP_SET_DS_ON = 0x00000000;
    private static final int DMS_OP_SET_DAP_PARAM = 0x01000000;
    private static final int DMS_OP_SET_DAP_PORT_PARAM = 0x02000000;
    private static final int DMS_OP_SET_SELECTED_PROFILE = 0x0A000000;

    /* Exact com.dolby.dax.DsParams IDs */
    private static final int DS_PARAM_IEQ_PRESET = 0x68;
    private static final int DS_PARAM_GEQ_ENABLE = 0x6A;
    private static final int DS_PARAM_GEQ_BAND_GAINS = 0x6E;

    private static final int[] ZEROS_20 = new int[EQ_DAP_BAND_COUNT];

    /* Android AudioSystem.DEVICE_OUT_* bitmasks for getDevicesForStream(STREAM_MUSIC) */
    private static final int DEV_OUT_SPEAKER = 0x2;
    private static final int DEV_OUT_WIRED_MASK = 0x4 | 0x8 | 0x20000;
    private static final int DEV_OUT_USB_MASK = 0x2000 | 0x4000 | 0x4000000;
    private static final int DEV_OUT_BT_MASK = 0x80 | 0x100 | 0x200 | 0x8000000 | 0x20000000;

    private static AudioEffect sDapEffect;
    private static Method sSetParamMethod;
    private static volatile boolean sLastEffectApplied = false;
    private static volatile boolean sApplyingEffect = false;
    private static volatile boolean sExpectedEnabled = true;

    private DolbyController() {}

    public static boolean isLastEffectApplied() {
        return sLastEffectApplied;
    }

    public static boolean isServiceProcess(Context ctx) {
        if (Build.VERSION.SDK_INT >= 28) {
            String proc = Application.getProcessName();
            if (proc != null) {
                return proc.equals(ctx.getPackageName());
            }
        }
        return true;
    }

    public static synchronized boolean isEffectHealthy() {
        if (!sLastEffectApplied || sDapEffect == null) {
            return false;
        }
        try {
            return sDapEffect.hasControl() && sDapEffect.getEnabled() == sExpectedEnabled;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void requestSync(Context ctx) {
        if (isServiceProcess(ctx)) {
            applyAll(ctx);
            return;
        }
        DolbySyncService.requestApply(ctx);
        Intent syncIntent = new Intent(ACTION_SYNC_REQUEST);
        syncIntent.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(syncIntent);
    }

    private static int classifyDeviceType(int type) {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
            return ROUTE_BLUETOOTH;
        }
        if (type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
            return ROUTE_USB;
        }
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
            return ROUTE_HEADPHONE;
        }
        return ROUTE_SPEAKER;
    }

    /**
     * Detects active media output route matching DsTuning port IDs:
     * 0 = internal_speaker, 3 = wired/analog headphone, 4 = bluetooth, 5 = usb headset/dac.
     * Prioritizes active STREAM_MUSIC routing so switching Media Output back to Speaker
     * while headphones/Bluetooth remain connected is accurately treated as ROUTE_SPEAKER.
     */
    public static int getActiveRoutePort(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return ROUTE_SPEAKER;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                AudioAttributes mediaAttrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                Method m = AudioManager.class.getMethod(
                        "getDevicesForAttributes", AudioAttributes.class);
                Object res = m.invoke(am, mediaAttrs);
                if (res instanceof Iterable<?>) {
                    int detected = ROUTE_SPEAKER;
                    boolean any = false;
                    for (Object item : (Iterable<?>) res) {
                        if (item instanceof AudioDeviceInfo) {
                            any = true;
                            int port = classifyDeviceType(((AudioDeviceInfo) item).getType());
                            if (port == ROUTE_BLUETOOTH) {
                                return ROUTE_BLUETOOTH;
                            } else if (port == ROUTE_USB) {
                                detected = ROUTE_USB;
                            } else if (port == ROUTE_HEADPHONE && detected == ROUTE_SPEAKER) {
                                detected = ROUTE_HEADPHONE;
                            }
                        }
                    }
                    if (any) {
                        return detected;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Method m = AudioManager.class.getMethod("getDevicesForStream", int.class);
            Object res = m.invoke(am, AudioManager.STREAM_MUSIC);
            if (res instanceof Integer) {
                int mask = (Integer) res;
                if (mask != 0) {
                    if ((mask & DEV_OUT_BT_MASK) != 0) {
                        return ROUTE_BLUETOOTH;
                    }
                    if ((mask & DEV_OUT_USB_MASK) != 0) {
                        return ROUTE_USB;
                    }
                    if ((mask & DEV_OUT_WIRED_MASK) != 0) {
                        return ROUTE_HEADPHONE;
                    }
                    if ((mask & DEV_OUT_SPEAKER) != 0) {
                        return ROUTE_SPEAKER;
                    }
                    return ROUTE_SPEAKER;
                }
            }
        } catch (Throwable ignored) {
        }
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (devices == null) {
            return ROUTE_SPEAKER;
        }
        int detected = ROUTE_SPEAKER;
        for (AudioDeviceInfo d : devices) {
            int port = classifyDeviceType(d.getType());
            if (port == ROUTE_BLUETOOTH) {
                return ROUTE_BLUETOOTH;
            } else if (port == ROUTE_USB) {
                detected = ROUTE_USB;
            } else if (port == ROUTE_HEADPHONE && detected == ROUTE_SPEAKER) {
                detected = ROUTE_HEADPHONE;
            }
        }
        return detected;
    }

    public static boolean isHeadphoneConnected(Context ctx) {
        return getActiveRoutePort(ctx) != ROUTE_SPEAKER;
    }

    public static boolean isAdvancedMode(Context ctx) {
        return DolbyConfigStore.load(ctx).advancedMode;
    }

    public static boolean canCustomize(Context ctx) {
        return isHeadphoneConnected(ctx) || isAdvancedMode(ctx);
    }

    public static void setAdvancedMode(Context ctx, boolean advanced) {
        DolbyConfigStore.update(ctx, cfg -> cfg.advancedMode = advanced);
        requestSync(ctx);
    }

    public static String routePrefix(Context ctx) {
        switch (getActiveRoutePort(ctx)) {
            case ROUTE_BLUETOOTH:
                return "bt_";
            case ROUTE_USB:
                return "usb_";
            case ROUTE_HEADPHONE:
                return "headphone_";
            case ROUTE_SPEAKER:
            default:
                return "speaker_";
        }
    }

    public static boolean isEnabled(Context ctx) {
        /* Authentic EMUI 10 behavior: speaker mode is always active unless Advanced Mode is enabled */
        if (!canCustomize(ctx)) {
            return true;
        }
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        return DolbyConfigStore.load(ctx).enabled[r];
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (!canCustomize(ctx)) {
            requestSync(ctx);
            return;
        }
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> cfg.enabled[r] = enabled);
        requestSync(ctx);
    }

    public static int getProfile(Context ctx) {
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        return DolbyConfigStore.load(ctx).profile[r];
    }

    public static void setProfile(Context ctx, int profile) {
        int norm = (profile == PROFILE_MOVIE || profile == PROFILE_MUSIC) ? profile : PROFILE_SMART;
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> cfg.profile[r] = norm);
        requestSync(ctx);
    }

    public static int getIeqPreset(Context ctx) {
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        return DolbyConfigStore.load(ctx).ieqPreset[r];
    }

    public static void setIeqPreset(Context ctx, int uiIeqPreset) {
        int norm = (uiIeqPreset >= IEQ_OPEN && uiIeqPreset <= IEQ_OFF) ? uiIeqPreset : IEQ_OFF;
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> cfg.ieqPreset[r] = norm);
        requestSync(ctx);
    }

    private static int clampProgress(int progress) {
        if (progress < EQ_PROGRESS_MIN) {
            return EQ_PROGRESS_MIN;
        }
        if (progress > EQ_PROGRESS_MAX) {
            return EQ_PROGRESS_MAX;
        }
        return progress;
    }

    public static int[] getEqBandsProgress(Context ctx) {
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        int[] src = DolbyConfigStore.load(ctx).eqBands[r];
        return Arrays.copyOf(src, EQ_BAND_COUNT);
    }

    public static void setEqBandsProgress(Context ctx, int[] progress) {
        if (progress == null || progress.length != EQ_BAND_COUNT) {
            return;
        }
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> {
            for (int i = 0; i < EQ_BAND_COUNT; i++) {
                cfg.eqBands[r][i] = clampProgress(progress[i]);
            }
        });
        requestSync(ctx);
    }

    public static boolean isEqChanged(Context ctx) {
        int[] bands = getEqBandsProgress(ctx);
        for (int p : bands) {
            if (p != EQ_PROGRESS_CENTER) {
                return true;
            }
        }
        return false;
    }

    public static void resetEqBands(Context ctx) {
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> Arrays.fill(cfg.eqBands[r], EQ_PROGRESS_CENTER));
        requestSync(ctx);
    }

    public static void resetAllToDefaults(Context ctx) {
        int r = DolbyConfigStore.routeIndex(routePrefix(ctx));
        DolbyConfigStore.update(ctx, cfg -> {
            cfg.profile[r] = PROFILE_SMART;
            cfg.ieqPreset[r] = IEQ_OFF;
            cfg.enabled[r] = true;
            Arrays.fill(cfg.eqBands[r], EQ_PROGRESS_CENTER);
        });
        requestSync(ctx);
    }

    public static int getDisplayRotationDegrees(Context ctx) {
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        if (dm == null) {
            return 0;
        }
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) {
            return 0;
        }
        switch (d.getRotation()) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            case Surface.ROTATION_0:
            default:
                return 0;
        }
    }

    @SuppressWarnings("deprecation")
    public static boolean isDisplayLandscape(Context ctx) {
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        if (dm == null) {
            return true;
        }
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) {
            return true;
        }
        Point pt = new Point();
        d.getRealSize(pt);
        return pt.x >= pt.y;
    }

    public static int getVolumeTier(AudioManager am) {
        if (am == null) {
            return 1;
        }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) {
            return 1;
        }
        int pct = (cur * 100) / max;
        if (pct <= 33) {
            return 0;
        } else if (pct <= 73) {
            return 1;
        } else {
            return 2;
        }
    }

    public static String profileNameZh(int profile) {
        switch (profile) {
            case PROFILE_MOVIE:
                return "電影院";
            case PROFILE_MUSIC:
                return "音樂";
            case PROFILE_SMART:
            default:
                return "智慧";
        }
    }

    private static String hisiProfileToken(boolean enabled, int profile) {
        if (!enabled) {
            return "off";
        }
        switch (profile) {
            case PROFILE_MOVIE:
                return "movie";
            case PROFILE_MUSIC:
                return "music";
            case PROFILE_SMART:
            default:
                return "smart";
        }
    }

    /** Stock HwDolby mapping: UI 0=開闊->1("open"), 1=豐富->2("rich"), 2=飽滿->3("focus"), 3=關閉->0("off"). */
    private static int uiIeqToDapPreset(int uiIeq) {
        switch (uiIeq) {
            case IEQ_OPEN:
                return 1;
            case IEQ_RICH:
                return 2;
            case IEQ_FOCUSED:
                return 3;
            case IEQ_OFF:
            default:
                return 0;
        }
    }

    private static String hisiIeqToken(boolean enabled, int profile, int uiIeq) {
        if (!enabled || profile != PROFILE_MUSIC) {
            return "off";
        }
        switch (uiIeq) {
            case IEQ_OPEN:
                return "open";
            case IEQ_RICH:
                return "rich";
            case IEQ_FOCUSED:
                return "focus";
            case IEQ_OFF:
            default:
                return "off";
        }
    }

    private static int dmsProfileId(int profile) {
        switch (profile) {
            case PROFILE_MOVIE:
                return DMS_PROFILE_MOVIE;
            case PROFILE_MUSIC:
                return DMS_PROFILE_MUSIC;
            case PROFILE_SMART:
            default:
                return DMS_PROFILE_DYNAMIC;
        }
    }

    /**
     * Matches exact tuning names in /odm/etc/dolby/dax-default.xml:
     * Speaker_portrait only defines volume_0 and volume_1; USB maps to Headphone_volume_*.
     */
    private static String tuningDeviceName(int routePort, boolean landscape, int volTier) {
        switch (routePort) {
            case ROUTE_BLUETOOTH:
                return "Headphone_bluetooth_" + volTier;
            case ROUTE_USB:
            case ROUTE_HEADPHONE:
                return "Headphone_volume_" + volTier;
            case ROUTE_SPEAKER:
            default: {
                int spkTier = landscape ? volTier : Math.min(volTier, 1);
                return (landscape ? "Speaker_landscape_volume_" : "Speaker_portrait_volume_")
                        + spkTier;
            }
        }
    }

    /**
     * Exact EMUI 10 DolbyAudioEffectSetting.setGraphicEqualizerBandGain() interpolation:
     * expands 10 UI slider gains (-12.0..+12.0 dB) into 20 SWDAP bands in 1/16 dB units.
     */
    private static int[] interpolateGeq20(int[] progress10) {
        float[] db = new float[EQ_BAND_COUNT];
        for (int i = 0; i < EQ_BAND_COUNT; i++) {
            db[i] = (clampProgress(progress10[i]) - EQ_PROGRESS_CENTER) * EQ_DB_STEP;
        }
        int[] out = new int[EQ_DAP_BAND_COUNT];
        for (int i = 0; i < EQ_BAND_COUNT - 1; i++) {
            out[2 * i] = Math.round(db[i] * 16.0f);
            out[2 * i + 1] = Math.round(((db[i] + db[i + 1]) * 0.5f) * 16.0f);
        }
        int last = Math.round(db[EQ_BAND_COUNT - 1] * 16.0f);
        out[18] = last;
        out[19] = last;
        return out;
    }

    private static String formatHisiGeqParams(int[] gains20) {
        StringBuilder sb = new StringBuilder(128);
        for (int group = 0; group < 4; group++) {
            if (group > 0) {
                sb.append(';');
            }
            sb.append("dolby_geq").append(group + 1).append('=');
            int base = group * 5;
            for (int k = 0; k < 5; k++) {
                if (k > 0) {
                    sb.append(':');
                }
                sb.append(gains20[base + k]);
            }
        }
        return sb.toString();
    }

    /**
     * Synchronizes both Huawei Hi6405 hardware DSP (audio.primary.hisi.so IPC 0xdd99/0xdd9a)
     * and ODM Dolby DsManager / libswdap.so global AudioEffect using factory dax-default.xml curves
     * backed by {@link DolbyConfigStore}.
     *
     * Only the persistent main service process ever creates or holds {@code sDapEffect} so killing
     * or closing the {@code :ui} process can never tear down the AudioEffect session.
     */
    public static synchronized void applyAll(Context ctx) {
        if (!isServiceProcess(ctx)) {
            requestSync(ctx);
            return;
        }
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return;
        }

        DolbyConfigStore.Config cfg = DolbyConfigStore.load(ctx);
        int routePort = getActiveRoutePort(ctx);
        String prefix;
        switch (routePort) {
            case ROUTE_BLUETOOTH:
                prefix = "bt_";
                break;
            case ROUTE_USB:
                prefix = "usb_";
                break;
            case ROUTE_HEADPHONE:
                prefix = "headphone_";
                break;
            case ROUTE_SPEAKER:
            default:
                prefix = "speaker_";
                break;
        }
        int r = DolbyConfigStore.routeIndex(prefix);
        boolean headphone = (routePort != ROUTE_SPEAKER);
        boolean canTune = headphone || cfg.advancedMode;
        boolean enabled = !canTune || cfg.enabled[r];
        int profile = cfg.profile[r];
        int uiIeq = cfg.ieqPreset[r];
        boolean isMusic = (profile == PROFILE_MUSIC);
        int ieqDapPreset = (enabled && isMusic) ? uiIeqToDapPreset(uiIeq) : 0;
        boolean geqActive = enabled && isMusic && (uiIeq == IEQ_OFF) && canTune;
        int[] eq20 = geqActive ? interpolateGeq20(cfg.eqBands[r]) : ZEROS_20;

        int rot = getDisplayRotationDegrees(ctx);
        boolean landscape = isDisplayLandscape(ctx);
        int volTier = getVolumeTier(am);
        int hisiTier = enabled ? ((headphone || landscape) ? volTier : Math.min(volTier, 1)) : 0;
        String tuningName = tuningDeviceName(routePort, landscape, volTier);

        /* 1. Sync 4-speaker Harman Kardon hardware DSP stereo channel direction (IPC 0xdd99) */
        am.setParameters("rotation=" + rot);

        /*
         * 2. Populate Hi6405 DSP 50-byte Dolby state block (mutually exclusive if/else-if keys
         * in audio.primary.hisi.so, committed by trigger key dolby_device -> IPC 0xdd9a).
         */
        am.setParameters("dolby_profile=" + hisiProfileToken(enabled, profile));
        am.setParameters("dolby_volume=volume_" + hisiTier);
        am.setParameters("dolby_orientation=" + rot);
        am.setParameters("dolby_ieq=" + hisiIeqToken(enabled, profile, uiIeq));
        am.setParameters(formatHisiGeqParams(eq20));
        am.setParameters("dolby_device=" + (headphone ? "headphone" : "speaker"));

        /* 3. Sync /odm/lib64/soundfx/libswdap.so & dms-hal-1-0 DsManager factory profiles */
        applySwDapEffect(ctx.getApplicationContext(), enabled, routePort, tuningName,
                dmsProfileId(profile), ieqDapPreset, geqActive, eq20, rot);

        /* 4. Notify Quick Settings Tile and :ui listeners */
        Intent broadcast = new Intent(ACTION_STATE_CHANGED);
        broadcast.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(broadcast);

        Log.i(TAG, "Applied Dolby Atmos: enabled=" + enabled
                + " routePort=" + routePort
                + " tuning=" + tuningName
                + " profile=" + hisiProfileToken(enabled, profile)
                + " dmsId=" + dmsProfileId(profile)
                + " ieqPreset=" + ieqDapPreset
                + " geqOn=" + geqActive
                + " volTier=" + volTier
                + " rot=" + rot);
    }

    private static void releaseEffectQuietly() {
        if (sDapEffect != null) {
            try {
                sDapEffect.release();
            } catch (Throwable ignored) {
            }
            sDapEffect = null;
        }
    }

    private static void applySwDapEffect(Context appCtx, boolean enabled, int routePort,
                                         String tuningName, int dmsProfId, int ieqDapPreset,
                                         boolean geqActive, int[] eq20, int rot) {
        boolean applied = false;
        sExpectedEnabled = enabled;
        sApplyingEffect = true;
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    if (sDapEffect == null) {
                        sDapEffect = AudioEffect.class
                                .getConstructor(UUID.class, UUID.class, int.class, int.class)
                                .newInstance(EFFECT_TYPE_DAP, EFFECT_UUID_DAP, 0, 0);
                        sDapEffect.setControlStatusListener((effect, controlGranted) -> {
                            if (!controlGranted && !sApplyingEffect) {
                                Log.w(TAG, "SW DAP lost effect control, requesting re-sync");
                                DolbySyncService.requestApply(appCtx);
                            }
                        });
                        sDapEffect.setEnableStatusListener((effect, nowEnabled) -> {
                            if (!sApplyingEffect && nowEnabled != sExpectedEnabled) {
                                Log.w(TAG, "SW DAP enable mismatch (" + nowEnabled
                                        + " != " + sExpectedEnabled + "), requesting re-sync");
                                DolbySyncService.requestApply(appCtx);
                            }
                        });
                    }
                    if (sSetParamMethod == null) {
                        sSetParamMethod = AudioEffect.class.getMethod(
                                "setParameter", byte[].class, byte[].class);
                    }

                    /* Enable/disable effect first so fresh AudioEffect instances accept parameters */
                    int rc = sDapEffect.setEnabled(enabled);
                    if (rc < 0 && attempt == 0) {
                        releaseEffectQuietly();
                        continue;
                    }
                    if (rc < 0) {
                        return;
                    }

                    /* Update screen rotation angle (0x21) and bypass state (0x12) */
                    invokeSetIntParam(EFFECT_PARAM_SET_ROTATION_ANGLE, rot);
                    invokeSetIntParam(EFFECT_PARAM_SET_BYPASS, enabled ? 0 : 1);

                    /* Select factory endpoint/orientation/volume tuning in DsManager (0x04) */
                    byte[] nameBytes = tuningName.getBytes(StandardCharsets.US_ASCII);
                    ByteBuffer tuneBuf = ByteBuffer.allocate(4 + nameBytes.length)
                            .order(ByteOrder.LITTLE_ENDIAN);
                    tuneBuf.putInt(routePort);
                    tuneBuf.put(nameBytes);
                    invokeSetRawParam(EFFECT_PARAM_SET_SELECTED_TUNING_DEVICE, tuneBuf.array());

                    /* Select DsManager DS_ON state (0x00000000) and factory profile 0/1/2 (0x0A000000) */
                    invokeDmsCommand(DMS_OP_SET_DS_ON, enabled ? 1 : 0);
                    if (enabled) {
                        invokeDmsCommand(DMS_OP_SET_SELECTED_PROFILE, dmsProfId);
                        if (dmsProfId == DMS_PROFILE_MUSIC) {
                            invokeDmsDapParam(DMS_PROFILE_MUSIC, DS_PARAM_IEQ_PRESET,
                                    new int[]{ieqDapPreset});
                            invokeDmsDapPortParam(DMS_PROFILE_MUSIC, routePort, DS_PARAM_GEQ_ENABLE,
                                    new int[]{geqActive ? 1 : 0});
                            invokeDmsDapParam(DMS_PROFILE_MUSIC, DS_PARAM_GEQ_BAND_GAINS, eq20);
                        }
                    }
                    applied = true;
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "SW DAP effect sync attempt " + attempt + ": " + t.getMessage());
                    releaseEffectQuietly();
                }
            }
        } finally {
            sApplyingEffect = false;
            sLastEffectApplied = applied;
        }
    }

    /** Matches DolbyAudioEffect.setIntParam(effEvt, val): [effEvt, count=1, val]. */
    private static void invokeDmsCommand(int opcode, int arg) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(opcode);
        b.putInt(1);
        b.putInt(arg);
        invokeSetRawParam(EFFECT_PARAM_SET_DAP_PARAM, b.array());
    }

    /** Matches DolbyAudioEffect.setDapParameter(profile, paramId, values[]). */
    private static void invokeDmsDapParam(int dmsProfile, int paramId, int[] values) throws Exception {
        ByteBuffer b = ByteBuffer.allocate((values.length + 4) * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(DMS_OP_SET_DAP_PARAM);
        b.putInt(values.length + 1);
        b.putInt(dmsProfile);
        b.putInt(paramId);
        for (int v : values) {
            b.putInt(v);
        }
        invokeSetRawParam(EFFECT_PARAM_SET_DAP_PARAM, b.array());
    }

    /** Matches DolbyAudioEffect.setDapParameter(profile, port, paramId, values[]). */
    private static void invokeDmsDapPortParam(int dmsProfile, int port, int paramId, int[] values)
            throws Exception {
        ByteBuffer b = ByteBuffer.allocate((values.length + 5) * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(DMS_OP_SET_DAP_PORT_PARAM);
        b.putInt(values.length + 1);
        b.putInt(dmsProfile);
        b.putInt(port);
        b.putInt(paramId);
        for (int v : values) {
            b.putInt(v);
        }
        invokeSetRawParam(EFFECT_PARAM_SET_DAP_PARAM, b.array());
    }

    private static void invokeSetIntParam(int paramId, int value) throws Exception {
        byte[] v = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
        invokeSetRawParam(paramId, v);
    }

    private static void invokeSetRawParam(int paramId, byte[] value) throws Exception {
        if (sDapEffect == null || sSetParamMethod == null) {
            return;
        }
        byte[] p = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(paramId).array();
        Object ret = sSetParamMethod.invoke(sDapEffect, p, value);
        if (ret instanceof Integer && ((Integer) ret) < 0) {
            Log.w(TAG, "setParameter(0x" + Integer.toHexString(paramId) + ") returned " + ret);
        }
    }
}
