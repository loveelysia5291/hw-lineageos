/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
import java.util.UUID;

public final class DolbyController {
    private static final String TAG = "SchumannDolby";
    private static final String PREFS_NAME = "huawei_dolby_prefs";
    public static final String ACTION_STATE_CHANGED = "org.lineageos.schumann.dolby.STATE_CHANGED";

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

    private static final String KEY_ADVANCED_MODE = "advanced_mode";

    /* Android AudioSystem.DEVICE_OUT_* bitmasks for getDevicesForStream(STREAM_MUSIC) */
    private static final int DEV_OUT_SPEAKER = 0x2;
    private static final int DEV_OUT_WIRED_MASK = 0x4 | 0x8 | 0x20000;
    private static final int DEV_OUT_USB_MASK = 0x2000 | 0x4000 | 0x4000000;
    private static final int DEV_OUT_BT_MASK = 0x80 | 0x100 | 0x200 | 0x8000000 | 0x20000000;

    private static AudioEffect sDapEffect;
    private static Method sSetParamMethod;
    private static volatile boolean sLastEffectApplied = false;

    private DolbyController() {}

    public static boolean isLastEffectApplied() {
        return sLastEffectApplied;
    }

    private static Context storageContext(Context ctx) {
        Context dps = ctx.createDeviceProtectedStorageContext();
        return dps != null ? dps : ctx;
    }

    public static SharedPreferences prefs(Context ctx) {
        return storageContext(ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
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
        return prefs(ctx).getBoolean(KEY_ADVANCED_MODE, false);
    }

    public static void setAdvancedMode(Context ctx, boolean advanced) {
        prefs(ctx).edit().putBoolean(KEY_ADVANCED_MODE, advanced).apply();
        applyAll(ctx);
    }

    public static String routePrefix(Context ctx) {
        return isHeadphoneConnected(ctx) ? "headphone_" : "speaker_";
    }

    private static String tuningKeyPrefix(Context ctx, int profile) {
        String rp = routePrefix(ctx);
        if (isAdvancedMode(ctx)) {
            return "adv_" + rp + "p" + profile + "_";
        }
        return rp;
    }

    public static boolean isEnabled(Context ctx) {
        /* Authentic EMUI 10 behavior: speaker mode is always active unless Advanced Mode is enabled */
        if (!isHeadphoneConnected(ctx)) {
            if (!isAdvancedMode(ctx)) {
                return true;
            }
            return prefs(ctx).getBoolean("speaker_enabled", true);
        }
        return prefs(ctx).getBoolean("headphone_enabled", true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (!isHeadphoneConnected(ctx)) {
            if (!isAdvancedMode(ctx)) {
                applyAll(ctx);
                return;
            }
            prefs(ctx).edit().putBoolean("speaker_enabled", enabled).apply();
            applyAll(ctx);
            return;
        }
        prefs(ctx).edit().putBoolean("headphone_enabled", enabled).apply();
        applyAll(ctx);
    }

    public static int getProfile(Context ctx) {
        String p = routePrefix(ctx);
        int prof = prefs(ctx).getInt(p + "profile", PROFILE_SMART);
        if (prof != PROFILE_SMART && prof != PROFILE_MOVIE && prof != PROFILE_MUSIC) {
            return PROFILE_SMART;
        }
        return prof;
    }

    public static void setProfile(Context ctx, int profile) {
        if (profile != PROFILE_SMART && profile != PROFILE_MOVIE && profile != PROFILE_MUSIC) {
            profile = PROFILE_SMART;
        }
        String p = routePrefix(ctx);
        prefs(ctx).edit().putInt(p + "profile", profile).apply();
        applyAll(ctx);
    }

    public static int getIeqPreset(Context ctx) {
        String p = tuningKeyPrefix(ctx, getProfile(ctx));
        int ieq = prefs(ctx).getInt(p + "ieq_preset", IEQ_OFF);
        if (ieq < IEQ_OPEN || ieq > IEQ_OFF) {
            return IEQ_OFF;
        }
        return ieq;
    }

    public static void setIeqPreset(Context ctx, int uiIeqPreset) {
        if (uiIeqPreset < IEQ_OPEN || uiIeqPreset > IEQ_OFF) {
            uiIeqPreset = IEQ_OFF;
        }
        String p = tuningKeyPrefix(ctx, getProfile(ctx));
        prefs(ctx).edit().putInt(p + "ieq_preset", uiIeqPreset).apply();
        applyAll(ctx);
    }

    private static String eqBandKeyPrefix(Context ctx) {
        if (isAdvancedMode(ctx)) {
            return tuningKeyPrefix(ctx, getProfile(ctx));
        }
        return "headphone_";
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
        SharedPreferences sp = prefs(ctx);
        String prefix = eqBandKeyPrefix(ctx);
        int[] out = new int[EQ_BAND_COUNT];
        for (int i = 0; i < EQ_BAND_COUNT; i++) {
            out[i] = clampProgress(sp.getInt(prefix + "eq_b" + i, EQ_PROGRESS_CENTER));
        }
        return out;
    }

    public static void setEqBandsProgress(Context ctx, int[] progress) {
        if (progress == null || progress.length != EQ_BAND_COUNT) {
            return;
        }
        String prefix = eqBandKeyPrefix(ctx);
        SharedPreferences.Editor ed = prefs(ctx).edit();
        for (int i = 0; i < EQ_BAND_COUNT; i++) {
            ed.putInt(prefix + "eq_b" + i, clampProgress(progress[i]));
        }
        ed.apply();
        applyAll(ctx);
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

    public static boolean isAnyAdvancedProfileDirty(Context ctx) {
        if (!isAdvancedMode(ctx)) {
            return false;
        }
        SharedPreferences sp = prefs(ctx);
        String rp = routePrefix(ctx);
        if (!isHeadphoneConnected(ctx) && !sp.getBoolean("speaker_enabled", true)) {
            return true;
        }
        int[] allProfiles = {PROFILE_SMART, PROFILE_MOVIE, PROFILE_MUSIC};
        for (int prof : allProfiles) {
            String p = "adv_" + rp + "p" + prof + "_";
            if (sp.getInt(p + "ieq_preset", IEQ_OFF) != IEQ_OFF) {
                return true;
            }
            for (int i = 0; i < EQ_BAND_COUNT; i++) {
                if (sp.getInt(p + "eq_b" + i, EQ_PROGRESS_CENTER) != EQ_PROGRESS_CENTER) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void resetEqBands(Context ctx) {
        String prefix = eqBandKeyPrefix(ctx);
        SharedPreferences.Editor ed = prefs(ctx).edit();
        for (int i = 0; i < EQ_BAND_COUNT; i++) {
            ed.putInt(prefix + "eq_b" + i, EQ_PROGRESS_CENTER);
        }
        ed.apply();
        applyAll(ctx);
    }

    public static void resetAllToDefaults(Context ctx) {
        String p = routePrefix(ctx);
        SharedPreferences.Editor ed = prefs(ctx).edit();
        ed.putInt(p + "profile", PROFILE_SMART);
        if (isAdvancedMode(ctx)) {
            if (isHeadphoneConnected(ctx)) {
                ed.putBoolean("headphone_enabled", true);
            } else {
                ed.putBoolean("speaker_enabled", true);
            }
            int[] allProfiles = {PROFILE_SMART, PROFILE_MOVIE, PROFILE_MUSIC};
            for (int prof : allProfiles) {
                String ap = "adv_" + p + "p" + prof + "_";
                ed.putInt(ap + "ieq_preset", IEQ_OFF);
                for (int i = 0; i < EQ_BAND_COUNT; i++) {
                    ed.putInt(ap + "eq_b" + i, EQ_PROGRESS_CENTER);
                }
            }
        } else {
            ed.putInt(p + "ieq_preset", IEQ_OFF);
            if (isHeadphoneConnected(ctx)) {
                ed.putBoolean("headphone_enabled", true);
                for (int i = 0; i < EQ_BAND_COUNT; i++) {
                    ed.putInt("headphone_eq_b" + i, EQ_PROGRESS_CENTER);
                }
            }
        }
        ed.apply();
        applyAll(ctx);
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

    private static String hisiIeqToken(boolean enabled, boolean allowTuning, int uiIeq) {
        if (!enabled || !allowTuning) {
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
     * and ODM Dolby DsManager / libswdap.so global AudioEffect using factory dax-default.xml curves.
     */
    public static synchronized void applyAll(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return;
        }

        int routePort = getActiveRoutePort(ctx);
        boolean headphone = (routePort != ROUTE_SPEAKER);
        boolean advanced = isAdvancedMode(ctx);
        boolean enabled = (!headphone && !advanced) || isEnabled(ctx);
        int profile = getProfile(ctx);
        int uiIeq = getIeqPreset(ctx);
        boolean allowTuning = advanced || (profile == PROFILE_MUSIC);
        int ieqDapPreset = (enabled && allowTuning) ? uiIeqToDapPreset(uiIeq) : 0;
        boolean geqActive = enabled && allowTuning && (advanced || headphone) && (uiIeq == IEQ_OFF);
        int[] eq20 = geqActive ? interpolateGeq20(getEqBandsProgress(ctx)) : ZEROS_20;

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
        am.setParameters("dolby_ieq=" + hisiIeqToken(enabled, allowTuning, uiIeq));
        am.setParameters(formatHisiGeqParams(eq20));
        am.setParameters("dolby_device=" + (headphone ? "headphone" : "speaker"));

        /* 3. Sync /odm/lib64/soundfx/libswdap.so & dms-hal-1-0 DsManager factory profiles */
        applySwDapEffect(enabled, allowTuning, routePort, tuningName, dmsProfileId(profile),
                ieqDapPreset, geqActive, eq20, rot);

        /* 4. Notify Quick Settings Tile and UI listeners */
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

    private static void applySwDapEffect(boolean enabled, boolean allowTuning, int routePort,
                                         String tuningName, int dmsProfId, int ieqDapPreset,
                                         boolean geqActive, int[] eq20, int rot) {
        boolean applied = false;
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    if (sDapEffect == null) {
                        sDapEffect = AudioEffect.class
                                .getConstructor(UUID.class, UUID.class, int.class, int.class)
                                .newInstance(EFFECT_TYPE_DAP, EFFECT_UUID_DAP, 0, 0);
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
                        if (allowTuning) {
                            invokeDmsDapParam(dmsProfId, DS_PARAM_IEQ_PRESET,
                                    new int[]{ieqDapPreset});
                            invokeDmsDapPortParam(dmsProfId, routePort, DS_PARAM_GEQ_ENABLE,
                                    new int[]{geqActive ? 1 : 0});
                            invokeDmsDapParam(dmsProfId, DS_PARAM_GEQ_BAND_GAINS, eq20);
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
