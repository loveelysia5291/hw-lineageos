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

    /** Custom slider offset: -100 (warmest) .. 0 (neutral) .. +100 (coolest). */
    public static int getTempSlider(Context ctx) {
        return prefs(ctx).getInt("temp_slider", 0);
    }

    public static void setTempPreset(Context ctx, int preset) {
        int slider = 0;
        if (preset == TEMP_WARM) {
            slider = -55;
        } else if (preset == TEMP_COOL) {
            slider = 55;
        }
        prefs(ctx).edit()
                .putInt("temp_preset", preset)
                .putInt("temp_slider", slider)
                .apply();
        applyAll(ctx);
    }

    public static void setCustomTempSlider(Context ctx, int slider) {
        int clamped = Math.max(-100, Math.min(100, slider));
        prefs(ctx).edit()
                .putInt("temp_preset", clamped == 0 ? TEMP_DEFAULT : TEMP_CUSTOM)
                .putInt("temp_slider", clamped)
                .apply();
        applyAll(ctx);
    }

    public static int[] computeRgbGains(int slider) {
        int s = Math.max(-100, Math.min(100, slider));
        int r = 32768;
        int g = 32768;
        int b = 32768;
        if (s < 0) {
            /* Warm: EMUI-like noticeable blue reduction & moderate green soften */
            int mag = -s;
            g = 32768 - (mag * 48);
            b = 32768 - (mag * 128);
        } else if (s > 0) {
            /* Cool: EMUI-like noticeable red reduction & moderate green soften */
            r = 32768 - (s * 100);
            g = 32768 - (s * 36);
        }
        return new int[]{r, g, b};
    }

    public static void applyAll(Context ctx) {
        int mode = getColorMode(ctx);
        int slider = getTempSlider(ctx);
        int[] rgb = computeRgbGains(slider);

        writeSysfs(SYSFS_COLOR_ENHANCE, mode == MODE_VIVID ? "1\n" : "0\n");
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
