/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Cross-process persistent configuration store backed by an atomic file in
 * device-protected storage (`files/dolby_tuning.conf`).
 *
 * The UI process writes user tuning parameters into this file and notifies
 * {@link DolbySyncService}, while the persistent service process reads this
 * file and exclusively owns the global {@code AudioEffect} and HAL parameters.
 */
public final class DolbyConfigStore {
    private static final String TAG = "SchumannDolbyCfg";
    public static final String CONFIG_FILE_NAME = "dolby_tuning.conf";
    private static final String LOCK_FILE_NAME = "dolby_tuning.lock";
    private static final String TEMP_FILE_NAME = "dolby_tuning.conf.tmp";
    private static final String LEGACY_PREFS_NAME = "huawei_dolby_prefs";

    private static final String KEY_ADVANCED_MODE = "advanced_mode";
    private static final String[] ROUTE_PREFIXES = {"speaker_", "headphone_", "bt_", "usb_"};

    private static final Object IN_PROC_LOCK = new Object();

    public static final class Config {
        public boolean advancedMode = false;
        public final boolean[] enabled = {true, true, true, true};
        public final int[] profile = {
                DolbyController.PROFILE_SMART,
                DolbyController.PROFILE_SMART,
                DolbyController.PROFILE_SMART,
                DolbyController.PROFILE_SMART,
        };
        public final int[] ieqPreset = {
                DolbyController.IEQ_OFF,
                DolbyController.IEQ_OFF,
                DolbyController.IEQ_OFF,
                DolbyController.IEQ_OFF,
        };
        public final int[][] eqBands = new int[ROUTE_PREFIXES.length][DolbyController.EQ_BAND_COUNT];

        public Config() {
            for (int r = 0; r < ROUTE_PREFIXES.length; r++) {
                for (int b = 0; b < DolbyController.EQ_BAND_COUNT; b++) {
                    eqBands[r][b] = DolbyController.EQ_PROGRESS_CENTER;
                }
            }
        }
    }

    private DolbyConfigStore() {}

    public interface Mutator {
        void mutate(Config cfg);
    }

    private static Context storageContext(Context ctx) {
        Context dps = ctx.createDeviceProtectedStorageContext();
        return dps != null ? dps : ctx;
    }

    public static File configDir(Context ctx) {
        File dir = storageContext(ctx).getFilesDir();
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static File configFile(Context ctx) {
        return new File(configDir(ctx), CONFIG_FILE_NAME);
    }

    public static int routeIndex(String prefix) {
        for (int i = 0; i < ROUTE_PREFIXES.length; i++) {
            if (ROUTE_PREFIXES[i].equals(prefix)) {
                return i;
            }
        }
        return 0;
    }

    private static int clampProfile(int profile) {
        if (profile != DolbyController.PROFILE_SMART
                && profile != DolbyController.PROFILE_MOVIE
                && profile != DolbyController.PROFILE_MUSIC) {
            return DolbyController.PROFILE_SMART;
        }
        return profile;
    }

    private static int clampIeq(int ieq) {
        if (ieq < DolbyController.IEQ_OPEN || ieq > DolbyController.IEQ_OFF) {
            return DolbyController.IEQ_OFF;
        }
        return ieq;
    }

    private static int clampProgress(int progress) {
        if (progress < DolbyController.EQ_PROGRESS_MIN) {
            return DolbyController.EQ_PROGRESS_MIN;
        }
        if (progress > DolbyController.EQ_PROGRESS_MAX) {
            return DolbyController.EQ_PROGRESS_MAX;
        }
        return progress;
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void decodeEqBands(String raw, int[] out) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        String[] parts = raw.split(",");
        int count = Math.min(parts.length, out.length);
        for (int i = 0; i < count; i++) {
            out[i] = clampProgress(parseIntSafe(parts[i], DolbyController.EQ_PROGRESS_CENTER));
        }
    }

    private static String encodeEqBands(int[] bands) {
        StringBuilder sb = new StringBuilder(48);
        for (int i = 0; i < bands.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(clampProgress(bands[i]));
        }
        return sb.toString();
    }

    private static Config readLegacyPrefs(Context ctx) {
        Config cfg = new Config();
        SharedPreferences sp = storageContext(ctx)
                .getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE);
        cfg.advancedMode = sp.getBoolean(KEY_ADVANCED_MODE, false);
        for (int r = 0; r < ROUTE_PREFIXES.length; r++) {
            String p = ROUTE_PREFIXES[r];
            cfg.enabled[r] = sp.getBoolean(p + "enabled", true);
            cfg.profile[r] = clampProfile(sp.getInt(p + "profile", DolbyController.PROFILE_SMART));
            cfg.ieqPreset[r] = clampIeq(sp.getInt(p + "ieq_preset", DolbyController.IEQ_OFF));
            for (int b = 0; b < DolbyController.EQ_BAND_COUNT; b++) {
                cfg.eqBands[r][b] = clampProgress(
                        sp.getInt(p + "eq_b" + b, DolbyController.EQ_PROGRESS_CENTER));
            }
        }
        return cfg;
    }

    private static Config readFileLocked(File file) {
        Config cfg = new Config();
        Properties props = new Properties();
        try (FileInputStream fis = new FileInputStream(file)) {
            props.load(new java.io.InputStreamReader(fis, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read " + file.getAbsolutePath() + ": " + t.getMessage());
            return cfg;
        }
        cfg.advancedMode = Boolean.parseBoolean(props.getProperty(KEY_ADVANCED_MODE, "false"));
        for (int r = 0; r < ROUTE_PREFIXES.length; r++) {
            String p = ROUTE_PREFIXES[r];
            cfg.enabled[r] = Boolean.parseBoolean(props.getProperty(p + "enabled", "true"));
            cfg.profile[r] = clampProfile(
                    parseIntSafe(props.getProperty(p + "profile"), DolbyController.PROFILE_SMART));
            cfg.ieqPreset[r] = clampIeq(
                    parseIntSafe(props.getProperty(p + "ieq_preset"), DolbyController.IEQ_OFF));
            decodeEqBands(props.getProperty(p + "eq_bands"), cfg.eqBands[r]);
        }
        return cfg;
    }

    private static void writeFileLocked(File dir, File target, Config cfg) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# Schumann Dolby Atmos tuning configuration\n");
        sb.append(KEY_ADVANCED_MODE).append('=').append(cfg.advancedMode).append('\n');
        for (int r = 0; r < ROUTE_PREFIXES.length; r++) {
            String p = ROUTE_PREFIXES[r];
            sb.append(p).append("enabled=").append(cfg.enabled[r]).append('\n');
            sb.append(p).append("profile=").append(clampProfile(cfg.profile[r])).append('\n');
            sb.append(p).append("ieq_preset=").append(clampIeq(cfg.ieqPreset[r])).append('\n');
            sb.append(p).append("eq_bands=").append(encodeEqBands(cfg.eqBands[r])).append('\n');
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        File tmp = new File(dir, TEMP_FILE_NAME);
        try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
            fos.write(bytes);
            fos.flush();
            fos.getFD().sync();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to write temp config: " + t.getMessage());
            return;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target, false)) {
                fos.write(bytes);
                fos.flush();
                fos.getFD().sync();
            } catch (Throwable t) {
                Log.e(TAG, "Failed to overwrite config: " + t.getMessage());
            }
            tmp.delete();
        }
    }

    private static Config ensureAndLoadLocked(Context ctx, File dir, File target) {
        if (target.isFile()) {
            return readFileLocked(target);
        }
        Config migrated = readLegacyPrefs(ctx);
        writeFileLocked(dir, target, migrated);
        return migrated;
    }

    public static Config load(Context ctx) {
        File dir = configDir(ctx);
        File target = new File(dir, CONFIG_FILE_NAME);
        File lockFile = new File(dir, LOCK_FILE_NAME);
        synchronized (IN_PROC_LOCK) {
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                return ensureAndLoadLocked(ctx, dir, target);
            } catch (Throwable t) {
                Log.w(TAG, "Lock error reading config, falling back unlocked: " + t.getMessage());
                return target.isFile() ? readFileLocked(target) : readLegacyPrefs(ctx);
            }
        }
    }

    public static Config update(Context ctx, Mutator mutator) {
        File dir = configDir(ctx);
        File target = new File(dir, CONFIG_FILE_NAME);
        File lockFile = new File(dir, LOCK_FILE_NAME);
        synchronized (IN_PROC_LOCK) {
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                Config cfg = ensureAndLoadLocked(ctx, dir, target);
                mutator.mutate(cfg);
                writeFileLocked(dir, target, cfg);
                return cfg;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to update config: " + t.getMessage());
                Config fallback = readLegacyPrefs(ctx);
                mutator.mutate(fallback);
                writeFileLocked(dir, target, fallback);
                return fallback;
            }
        }
    }
}
