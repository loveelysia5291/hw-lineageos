/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

public final class DolbyController {
    private static final String TAG = "SchumannDolby";
    private static final String PREFS_NAME = "huawei_dolby_prefs";
    public static final String ACTION_STATE_CHANGED = "org.lineageos.schumann.dolby.STATE_CHANGED";

    public static final int PROFILE_SMART = 1;
    public static final int PROFILE_MOVIE = 2;
    public static final int PROFILE_MUSIC = 3;

    public static final int IEQ_OFF = 0;
    public static final int IEQ_OPEN = 1;
    public static final int IEQ_RICH = 2;
    public static final int IEQ_FOCUS = 3;

    public static final int BAND_COUNT = 10;
    public static final String[] BAND_LABELS = {
            "32", "64", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"
    };

    private static final UUID EFFECT_TYPE_DAP =
            UUID.fromString("46d279d9-9be7-453d-9d7c-ef937f675587");
    private static final UUID EFFECT_UUID_DAP =
            UUID.fromString("9d4921da-8225-4f29-aefa-39537a04bcaa");

    /* libswdap.so EffectContext::setParam command IDs */
    private static final int EFFECT_PARAM_SET_VALUES = 0x00;
    private static final int EFFECT_PARAM_SET_DAP_PARAM = 0x05;
    private static final int EFFECT_PARAM_SET_BYPASS = 0x20;
    private static final int EFFECT_PARAM_SET_ROTATION_ANGLE = 0x21;

    /* Dolby DAP 4-char little-endian FOURCC parameter IDs */
    private static final int FOURCC_DVLE = 0x656c7664; /* 'dvle' volume leveler enable */
    private static final int FOURCC_DEON = 0x6e6f6564; /* 'deon' dialogue enhancer enable */
    private static final int FOURCC_IEON = 0x6e6f6569; /* 'ieon' intelligent EQ enable */
    private static final int FOURCC_IEBT = 0x74626569; /* 'iebt' intelligent EQ preset */
    private static final int FOURCC_GEON = 0x6e6f6567; /* 'geon' graphic EQ enable */
    private static final int FOURCC_GEBG = 0x67626567; /* 'gebg' graphic EQ band gains */
    private static final int FOURCC_VDHE = 0x65686476; /* 'vdhe' headphone surround */
    private static final int FOURCC_VSPE = 0x65707376; /* 'vspe' speaker virtualizer */

    private static AudioEffect sDapEffect;
    private static Method sSetParamMethod;

    private DolbyController() {}

    private static Context storageContext(Context ctx) {
        Context dps = ctx.createDeviceProtectedStorageContext();
        return dps != null ? dps : ctx;
    }

    public static SharedPreferences prefs(Context ctx) {
        return storageContext(ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isHeadphoneConnected(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return false;
        }
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (devices == null) {
            return false;
        }
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || t == AudioDeviceInfo.TYPE_USB_HEADSET
                    || t == AudioDeviceInfo.TYPE_USB_DEVICE
                    || t == AudioDeviceInfo.TYPE_USB_ACCESSORY
                    || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                    || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                return true;
            }
        }
        return false;
    }

    public static String routePrefix(Context ctx) {
        return isHeadphoneConnected(ctx) ? "headphone_" : "speaker_";
    }

    public static boolean isEnabled(Context ctx) {
        String p = routePrefix(ctx);
        return prefs(ctx).getBoolean(p + "enabled", true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        String p = routePrefix(ctx);
        prefs(ctx).edit().putBoolean(p + "enabled", enabled).apply();
        applyAll(ctx);
    }

    public static int getProfile(Context ctx) {
        String p = routePrefix(ctx);
        return prefs(ctx).getInt(p + "profile", PROFILE_SMART);
    }

    public static void setProfile(Context ctx, int profile) {
        String p = routePrefix(ctx);
        prefs(ctx).edit().putInt(p + "profile", profile).apply();
        applyAll(ctx);
    }

    public static int getIeq(Context ctx) {
        String p = routePrefix(ctx);
        return prefs(ctx).getInt(p + "ieq", IEQ_OFF);
    }

    public static void setIeq(Context ctx, int ieq) {
        String p = routePrefix(ctx);
        prefs(ctx).edit().putInt(p + "ieq", ieq).apply();
        applyAll(ctx);
    }

    public static boolean isCustomGeqEnabled(Context ctx) {
        String p = routePrefix(ctx);
        return prefs(ctx).getBoolean(p + "geq_on", false);
    }

    public static void setCustomGeqEnabled(Context ctx, boolean on) {
        String p = routePrefix(ctx);
        prefs(ctx).edit().putBoolean(p + "geq_on", on).apply();
        applyAll(ctx);
    }

    /** Returns 10-band gains in tenth-dB (-120 .. +120 => -12.0 dB .. +12.0 dB). */
    public static int[] getGeqBandsTenthDb(Context ctx) {
        String p = routePrefix(ctx);
        String raw = prefs(ctx).getString(p + "geq_bands", "0,0,0,0,0,0,0,0,0,0");
        int[] out = new int[BAND_COUNT];
        if (raw != null) {
            String[] parts = raw.split(",");
            for (int i = 0; i < Math.min(BAND_COUNT, parts.length); i++) {
                try {
                    out[i] = Math.max(-120, Math.min(120, Integer.parseInt(parts[i].trim())));
                } catch (NumberFormatException ignored) {
                    out[i] = 0;
                }
            }
        }
        return out;
    }

    public static void setGeqBandsTenthDb(Context ctx, int[] tenthDb) {
        String p = routePrefix(ctx);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BAND_COUNT; i++) {
            if (i > 0) sb.append(',');
            int v = (tenthDb != null && i < tenthDb.length)
                    ? Math.max(-120, Math.min(120, tenthDb[i])) : 0;
            sb.append(v);
        }
        prefs(ctx).edit()
                .putString(p + "geq_bands", sb.toString())
                .putBoolean(p + "geq_on", true)
                .apply();
        applyAll(ctx);
    }

    public static void resetGeqBands(Context ctx) {
        String p = routePrefix(ctx);
        prefs(ctx).edit()
                .putString(p + "geq_bands", "0,0,0,0,0,0,0,0,0,0")
                .putBoolean(p + "geq_on", false)
                .apply();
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

    public static String profileNameZh(int profile) {
        switch (profile) {
            case PROFILE_MOVIE:
                return "電影";
            case PROFILE_MUSIC:
                return "音樂";
            case PROFILE_SMART:
            default:
                return "智能";
        }
    }

    private static String profileParamToken(boolean enabled, int profile) {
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

    private static String ieqParamToken(boolean enabled, int profile, int ieq) {
        if (!enabled || profile == PROFILE_MOVIE) {
            return "off";
        }
        switch (ieq) {
            case IEQ_OPEN:
                return "open";
            case IEQ_RICH:
                return "rich";
            case IEQ_FOCUS:
                return "focus";
            case IEQ_OFF:
            default:
                return "off";
        }
    }

    /**
     * Maps 10 UI graphic EQ bands (-120..+120 tenth-dB) smoothly onto Huawei Hi6405
     * DSP's 20 Q4 fixed-point bands (1/16 dB units: -192..+192).
     */
    private static int[] build20BandQ4Gains(boolean active, int[] tenthDb10) {
        int[] q4 = new int[20];
        if (!active || tenthDb10 == null) {
            return q4;
        }
        for (int i = 0; i < 10; i++) {
            int cur = Math.round((tenthDb10[i] / 10.0f) * 16.0f);
            int nxt = Math.round((tenthDb10[Math.min(9, i + 1)] / 10.0f) * 16.0f);
            q4[i * 2] = Math.max(-192, Math.min(192, cur));
            q4[i * 2 + 1] = Math.max(-192, Math.min(192, (cur + nxt) / 2));
        }
        return q4;
    }

    /**
     * Synchronizes both Huawei Hi6405 hardware DSP (audio.primary.hisi.so IPC 0xdd99/0xdd9a)
     * and ODM Dolby software DAP AudioEffect / dms-hal-1-0.
     */
    public static synchronized void applyAll(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return;
        }

        boolean headphone = isHeadphoneConnected(ctx);
        boolean enabled = isEnabled(ctx);
        int profile = getProfile(ctx);
        int ieq = getIeq(ctx);
        boolean geqActive = enabled && profile == PROFILE_MUSIC && isCustomGeqEnabled(ctx);
        int[] geq10 = getGeqBandsTenthDb(ctx);
        int[] geq20 = build20BandQ4Gains(geqActive, geq10);
        int rot = getDisplayRotationDegrees(ctx);

        /* 1. Sync 4-speaker Harman Kardon hardware DSP stereo channel direction (IPC 0xdd99) */
        am.setParameters("rotation=" + rot);

        /*
         * 2. Populate Hi6405 DSP 50-byte Dolby state block.
         * Note: audio.primary.hisi.so parses each key in a mutually exclusive if/else-if chain
         * (except dolby_geq1..4 which loops 1..4 inside one branch), so each key must be sent
         * as its own setParameters() call before committing via dolby_device!
         */
        am.setParameters("dolby_profile=" + profileParamToken(enabled, profile));
        am.setParameters("dolby_volume=" + (enabled ? "volume_1" : "volume_0"));
        am.setParameters("dolby_orientation=" + rot);
        am.setParameters("dolby_ieq=" + ieqParamToken(enabled, profile, ieq));

        StringBuilder sbGeq = new StringBuilder(160);
        for (int g = 0; g < 4; g++) {
            if (g > 0) sbGeq.append(';');
            sbGeq.append("dolby_geq").append(g + 1).append('=');
            for (int k = 0; k < 5; k++) {
                if (k > 0) sbGeq.append(':');
                sbGeq.append(geq20[g * 5 + k]);
            }
        }
        am.setParameters(sbGeq.toString());

        /* 3. Commit full 50-byte block to Hi6405 DSP via trigger key dolby_device (IPC 0xdd9a) */
        am.setParameters("dolby_device=" + (headphone ? "headphone" : "speaker"));

        /* 4. Sync /odm/lib64/soundfx/libswdap.so & dms-hal-1-0 global AudioEffect */
        applySwDapEffect(enabled, headphone, profile, ieq, geqActive, geq20, rot);

        /* 5. Notify Quick Settings Tile and UI listeners */
        Intent broadcast = new Intent(ACTION_STATE_CHANGED);
        broadcast.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(broadcast);

        Log.i(TAG, "Applied Dolby Atmos: enabled=" + enabled
                + " device=" + (headphone ? "headphone" : "speaker")
                + " profile=" + profileParamToken(enabled, profile)
                + " ieq=" + ieqParamToken(enabled, profile, ieq)
                + " geq=" + geqActive + " rot=" + rot);
    }

    private static void applySwDapEffect(boolean enabled, boolean headphone, int profile,
                                         int ieq, boolean geqActive, int[] geq20, int rot) {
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

            invokeSetIntParam(EFFECT_PARAM_SET_ROTATION_ANGLE, rot);
            invokeSetIntParam(EFFECT_PARAM_SET_BYPASS, enabled ? 0 : 1);

            if (enabled) {
                int audioDev = headphone ? 0x00000008 /* WIRED_HEADPHONE */ : 0x00000002 /* SPEAKER */;
                int deon = (profile == PROFILE_MOVIE || profile == PROFILE_SMART) ? 1 : 0;
                int dvle = (profile == PROFILE_MOVIE || profile == PROFILE_SMART) ? 1 : 0;
                int virt = (profile == PROFILE_MOVIE || profile == PROFILE_SMART
                        || (headphone && profile == PROFILE_MUSIC)) ? 1 : 0;
                int ieon = (profile != PROFILE_MOVIE && ieq != IEQ_OFF) ? 1 : 0;
                int geon = geqActive ? 1 : 0;

                /* EffectParamParser binary buffer: [active_dev, num_params, (dev, fourcc, len, vals...)...] */
                ByteBuffer buf = ByteBuffer.allocate(4 * (2 + 6 * 4 + 3 + 20))
                        .order(ByteOrder.LITTLE_ENDIAN);
                buf.putInt(audioDev);
                buf.putInt(7);

                putSingleParam(buf, audioDev, FOURCC_DEON, deon);
                putSingleParam(buf, audioDev, FOURCC_DVLE, dvle);
                putSingleParam(buf, audioDev, headphone ? FOURCC_VDHE : FOURCC_VSPE, virt);
                putSingleParam(buf, audioDev, FOURCC_IEON, ieon);
                putSingleParam(buf, audioDev, FOURCC_IEBT, ieq);
                putSingleParam(buf, audioDev, FOURCC_GEON, geon);

                buf.putInt(audioDev);
                buf.putInt(FOURCC_GEBG);
                buf.putInt(20);
                for (int i = 0; i < 20; i++) {
                    buf.putInt(geq20[i]);
                }

                byte[] payload = new byte[buf.position()];
                buf.flip();
                buf.get(payload);

                byte[] cmd0 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(EFFECT_PARAM_SET_VALUES).array();
                byte[] cmd5 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(EFFECT_PARAM_SET_DAP_PARAM).array();
                sSetParamMethod.invoke(sDapEffect, cmd5, payload);
                sSetParamMethod.invoke(sDapEffect, cmd0, payload);
            }
            sDapEffect.setEnabled(enabled);
        } catch (Throwable t) {
            /* Graceful fallback: Hi6405 hardware DSP is already active even if SW effect is absent */
            Log.w(TAG, "SW DAP effect sync note: " + t.getMessage());
        }
    }

    private static void putSingleParam(ByteBuffer buf, int dev, int fourcc, int val) {
        buf.putInt(dev);
        buf.putInt(fourcc);
        buf.putInt(1);
        buf.putInt(val);
    }

    private static void invokeSetIntParam(int paramId, int value) throws Exception {
        if (sDapEffect == null || sSetParamMethod == null) {
            return;
        }
        byte[] p = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(paramId).array();
        byte[] v = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
        sSetParamMethod.invoke(sDapEffect, p, v);
    }
}
