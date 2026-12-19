/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Point;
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

    public static final int ROUTE_SPEAKER = 0;
    public static final int ROUTE_HEADPHONE = 3;
    public static final int ROUTE_BLUETOOTH = 4;
    public static final int ROUTE_USB = 5;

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
    private static final int DMS_OP_SET_SELECTED_PROFILE = 0x0A000000;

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

    /**
     * Detects active external headphone/earphone output route matching DsManager Port enum:
     * 0 = internal_speaker, 3 = wired/analog headphone, 4 = bluetooth, 5 = usb headset/dac.
     */
    public static int getActiveRoutePort(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) {
            return ROUTE_SPEAKER;
        }
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (devices == null) {
            return ROUTE_SPEAKER;
        }
        int detected = ROUTE_SPEAKER;
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                    || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                return ROUTE_BLUETOOTH;
            } else if (t == AudioDeviceInfo.TYPE_USB_HEADSET
                    || t == AudioDeviceInfo.TYPE_USB_DEVICE
                    || t == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
                detected = ROUTE_USB;
            } else if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                if (detected == ROUTE_SPEAKER) {
                    detected = ROUTE_HEADPHONE;
                }
            }
        }
        return detected;
    }

    public static boolean isHeadphoneConnected(Context ctx) {
        return getActiveRoutePort(ctx) != ROUTE_SPEAKER;
    }

    public static String routePrefix(Context ctx) {
        return isHeadphoneConnected(ctx) ? "headphone_" : "speaker_";
    }

    public static boolean isEnabled(Context ctx) {
        /* Authentic EMUI 10 behavior: built-in quad-speaker mode is always active */
        if (!isHeadphoneConnected(ctx)) {
            return true;
        }
        return prefs(ctx).getBoolean("headphone_enabled", true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (!isHeadphoneConnected(ctx)) {
            prefs(ctx).edit().putBoolean("speaker_enabled", true).apply();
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

    private static int dmsProfileId(int profile) {
        switch (profile) {
            case PROFILE_MOVIE:
                return 1; /* Movie in dax-default.xml */
            case PROFILE_MUSIC:
                return 2; /* Music in dax-default.xml */
            case PROFILE_SMART:
            default:
                return 0; /* Dynamic in dax-default.xml */
        }
    }

    private static String tuningDeviceName(int routePort, boolean landscape, int volTier) {
        switch (routePort) {
            case ROUTE_BLUETOOTH:
                return "Headphone_bluetooth_" + volTier;
            case ROUTE_USB:
                return "Headphone_volume_" + volTier + "_usb";
            case ROUTE_HEADPHONE:
                return "Headphone_volume_" + volTier;
            case ROUTE_SPEAKER:
            default:
                return (landscape ? "Speaker_landscape_volume_" : "Speaker_portrait_volume_")
                        + volTier;
        }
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
        boolean enabled = !headphone || isEnabled(ctx);
        int profile = getProfile(ctx);
        int rot = getDisplayRotationDegrees(ctx);
        boolean landscape = isDisplayLandscape(ctx);
        int volTier = getVolumeTier(am);
        String tuningName = tuningDeviceName(routePort, landscape, volTier);

        /* 1. Sync 4-speaker Harman Kardon hardware DSP stereo channel direction (IPC 0xdd99) */
        am.setParameters("rotation=" + rot);

        /*
         * 2. Populate Hi6405 DSP 50-byte Dolby state block (mutually exclusive if/else-if keys
         * in audio.primary.hisi.so, committed by trigger key dolby_device -> IPC 0xdd9a).
         */
        am.setParameters("dolby_profile=" + hisiProfileToken(enabled, profile));
        am.setParameters("dolby_volume=volume_" + (enabled ? volTier : 0));
        am.setParameters("dolby_orientation=" + rot);
        am.setParameters("dolby_ieq=off");
        am.setParameters("dolby_geq1=0:0:0:0:0;dolby_geq2=0:0:0:0:0;dolby_geq3=0:0:0:0:0;dolby_geq4=0:0:0:0:0");
        am.setParameters("dolby_device=" + (headphone ? "headphone" : "speaker"));

        /* 3. Sync /odm/lib64/soundfx/libswdap.so & dms-hal-1-0 DsManager factory profiles */
        applySwDapEffect(enabled, routePort, tuningName, dmsProfileId(profile), rot);

        /* 4. Notify Quick Settings Tile and UI listeners */
        Intent broadcast = new Intent(ACTION_STATE_CHANGED);
        broadcast.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(broadcast);

        Log.i(TAG, "Applied Dolby Atmos: enabled=" + enabled
                + " routePort=" + routePort
                + " tuning=" + tuningName
                + " profile=" + hisiProfileToken(enabled, profile)
                + " dmsId=" + dmsProfileId(profile)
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

    private static void applySwDapEffect(boolean enabled, int routePort, String tuningName,
                                         int dmsProfId, int rot) {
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
                }

                int rc = sDapEffect.setEnabled(enabled);
                if (rc < 0 && attempt == 0) {
                    releaseEffectQuietly();
                    continue;
                }
                return;
            } catch (Throwable t) {
                Log.w(TAG, "SW DAP effect sync attempt " + attempt + ": " + t.getMessage());
                releaseEffectQuietly();
            }
        }
    }

    private static void invokeDmsCommand(int opcode, int arg) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(opcode);
        b.putInt(0);
        b.putInt(arg);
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
