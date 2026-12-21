/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Controls Kirin 980 DSS 3D GMP (/fb0/color_enhance) and 12-bit XCC (/fb0/rgb)
 * using exact Huawei EMUI 10 ColorTemperMgr / ColorXmlReader 6-sector math.
 * Kernel patch persists both sysfs values across screen sleep/wake cycles.
 */
public final class DisplayColorController {
    private static final String TAG = "SchumannColorMode";
    private static final String PREFS_NAME = "huawei_display_color_prefs";

    private static final String SYSFS_COLOR_ENHANCE =
            "/sys/devices/virtual/graphics/fb0/color_enhance";
    private static final String SYSFS_RGB =
            "/sys/devices/virtual/graphics/fb0/rgb";

    public static final int MODE_STANDARD_SRGB = 0; /* 3D GMP factory sRGB */
    public static final int MODE_VIVID = 1;         /* Native wide gamut */

    public static final int TEMP_DEFAULT = 0;
    public static final int TEMP_WARM = 1;
    public static final int TEMP_COOL = 2;
    public static final int TEMP_CUSTOM = 3;

    /* Stock Huawei Settings ColorTemperMgr 660x660 coordinate space */
    public static final float WHEEL_SIZE = 660.0f;
    public static final float WHEEL_RADIUS = 330.0f;
    public static final float DEFAULT_X = 330.0f;
    public static final float DEFAULT_Y = 330.0f;
    public static final float WARM_X = 140.0f;
    public static final float WARM_Y = 220.0f;
    public static final float COOL_X = 520.0f;
    public static final float COOL_Y = 440.0f;

    /* Stock ColorXmlReader::loadDefaultConfig rim alphas */
    private static final float ALPHA_R = 0.96f;
    private static final float ALPHA_G = 0.95f;
    private static final float ALPHA_B = 0.95f;
    private static final float ALPHA_C = 0.95f;
    private static final float ALPHA_M = 0.95f;
    private static final float ALPHA_Y = 0.90f;

    private DisplayColorController() {}

    private static SharedPreferences prefs(Context ctx) {
        Context dps = ctx.createDeviceProtectedStorageContext();
        return (dps != null ? dps : ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isHardwareSupported() {
        return new File(SYSFS_COLOR_ENHANCE).exists();
    }

    public static int getColorMode(Context ctx) {
        return prefs(ctx).getInt("color_mode", MODE_STANDARD_SRGB);
    }

    public static void setColorMode(Context ctx, int mode) {
        int m = (mode == MODE_VIVID) ? MODE_VIVID : MODE_STANDARD_SRGB;
        prefs(ctx).edit().putInt("color_mode", m).apply();
        applyAll(ctx);
    }

    public static int getTempPreset(Context ctx) {
        return prefs(ctx).getInt("temp_preset", TEMP_DEFAULT);
    }

    public static float getWheelX(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp.contains("wheel_x")) {
            return sp.getFloat("wheel_x", DEFAULT_X);
        }
        int preset = getTempPreset(ctx);
        if (preset == TEMP_WARM) {
            return WARM_X;
        }
        if (preset == TEMP_COOL) {
            return COOL_X;
        }
        return DEFAULT_X;
    }

    public static float getWheelY(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp.contains("wheel_y")) {
            return sp.getFloat("wheel_y", DEFAULT_Y);
        }
        int preset = getTempPreset(ctx);
        if (preset == TEMP_WARM) {
            return WARM_Y;
        }
        if (preset == TEMP_COOL) {
            return COOL_Y;
        }
        return DEFAULT_Y;
    }

    public static void setTempPreset(Context ctx, int preset) {
        float x = DEFAULT_X;
        float y = DEFAULT_Y;
        int normalized = TEMP_DEFAULT;
        if (preset == TEMP_WARM) {
            x = WARM_X;
            y = WARM_Y;
            normalized = TEMP_WARM;
        } else if (preset == TEMP_COOL) {
            x = COOL_X;
            y = COOL_Y;
            normalized = TEMP_COOL;
        }
        prefs(ctx).edit()
                .putInt("temp_preset", normalized)
                .putFloat("wheel_x", x)
                .putFloat("wheel_y", y)
                .apply();
        applyAll(ctx);
    }

    public static float[] clampToWheel(float x, float y) {
        float dx = x - WHEEL_RADIUS;
        float dy = y - WHEEL_RADIUS;
        float dist = (float) Math.hypot(dx, dy);
        if (dist > WHEEL_RADIUS && dist > 0.0001f) {
            float scale = WHEEL_RADIUS / dist;
            return new float[]{
                    WHEEL_RADIUS + dx * scale,
                    WHEEL_RADIUS + dy * scale
            };
        }
        return new float[]{x, y};
    }

    public static void setCustomWheelPos(Context ctx, float x, float y) {
        float[] clamped = clampToWheel(x, y);
        prefs(ctx).edit()
                .putInt("temp_preset", TEMP_CUSTOM)
                .putFloat("wheel_x", clamped[0])
                .putFloat("wheel_y", clamped[1])
                .apply();
        applyAll(ctx);
    }

    private static float lerp(float a, float b, float t) {
        return a * (1.0f - t) + b * t;
    }

    /**
     * Exact port of Huawei ColorTemperMgr::getRGBGain / gainCalc / colorInterpo.
     * 0 deg (top)=Red, 60 deg=Magenta, 120 deg=Blue, 180 deg=Cyan, 240 deg=Green, 300 deg=Yellow.
     */
    public static float[] computeWheelRgbFloats(float x, float y) {
        float dx = x - WHEEL_RADIUS;
        float dy = y - WHEEL_RADIUS;
        float dist = (float) Math.hypot(dx, dy);
        if (dist <= 0.001f) {
            return new float[]{1.0f, 1.0f, 1.0f};
        }

        float ratio = Math.max(-1.0f, Math.min(1.0f, dx / dist));
        double rad = Math.asin(ratio);
        if (dy > 0.0f) {
            rad = Math.PI - rad;
        } else if (rad < 0.0d) {
            rad += Math.PI * 2.0d;
        }

        float deg = (float) (rad * 180.0d / Math.PI);
        float sectorPos = deg / 60.0f;
        int sector = Math.max(0, Math.min(5, (int) Math.floor(sectorPos)));
        float frac = Math.max(0.0f, Math.min(1.0f, sectorPos - sector));
        float rNorm = Math.max(0.0f, Math.min(1.0f, dist / WHEEL_RADIUS));

        float r1, g1, b1;
        float r2, g2, b2;
        switch (sector) {
            case 0: /* Red -> Magenta */
                r1 = 1.0f; g1 = ALPHA_R; b1 = ALPHA_R;
                r2 = 1.0f; g2 = ALPHA_M; b2 = 1.0f;
                break;
            case 1: /* Magenta -> Blue */
                r1 = 1.0f; g1 = ALPHA_M; b1 = 1.0f;
                r2 = ALPHA_B; g2 = ALPHA_B; b2 = 1.0f;
                break;
            case 2: /* Blue -> Cyan */
                r1 = ALPHA_B; g1 = ALPHA_B; b1 = 1.0f;
                r2 = ALPHA_C; g2 = 1.0f; b2 = 1.0f;
                break;
            case 3: /* Cyan -> Green */
                r1 = ALPHA_C; g1 = 1.0f; b1 = 1.0f;
                r2 = ALPHA_G; g2 = 1.0f; b2 = ALPHA_G;
                break;
            case 4: /* Green -> Yellow */
                r1 = ALPHA_G; g1 = 1.0f; b1 = ALPHA_G;
                r2 = 1.0f; g2 = 1.0f; b2 = ALPHA_Y;
                break;
            case 5: /* Yellow -> Red */
            default:
                r1 = 1.0f; g1 = 1.0f; b1 = ALPHA_Y;
                r2 = 1.0f; g2 = ALPHA_R; b2 = ALPHA_R;
                break;
        }

        float rEdge = lerp(r1, r2, frac);
        float gEdge = lerp(g1, g2, frac);
        float bEdge = lerp(b1, b2, frac);
        return new float[]{
                lerp(1.0f, rEdge, rNorm),
                lerp(1.0f, gEdge, rNorm),
                lerp(1.0f, bEdge, rNorm)
        };
    }

    public static int[] computeRgbGains(Context ctx) {
        float[] f = computeWheelRgbFloats(getWheelX(ctx), getWheelY(ctx));
        int[] out = new int[3];
        for (int i = 0; i < 3; i++) {
            int val = Math.round(f[i] * 32768.0f);
            out[i] = Math.max(16384, Math.min(32768, val));
        }
        return out;
    }

    public static synchronized void applyAll(Context ctx) {
        int enhance = (getColorMode(ctx) == MODE_VIVID) ? 1 : 0;
        int[] rgb = computeRgbGains(ctx);
        writeSysfs(SYSFS_COLOR_ENHANCE, enhance == 1 ? "1\n" : "0\n");
        writeSysfs(SYSFS_RGB, rgb[0] + " " + rgb[1] + " " + rgb[2] + "\n");
    }

    private static void writeSysfs(String path, String value) {
        File f = new File(path);
        if (!f.exists()) {
            return;
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(value.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
        } catch (Throwable t) {
            Log.w(TAG, "Failed writing " + path + ": " + t.getMessage());
        }
    }
}
