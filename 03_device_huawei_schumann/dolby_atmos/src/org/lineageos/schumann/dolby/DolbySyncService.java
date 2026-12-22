/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Display;

public final class DolbySyncService extends Service {
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    private static final long DOLBY_SYNC_DEBOUNCE_MS = 60L;
    private static final long[] BOOT_RETRY_DELAYS_MS = {1200L, 2000L, 3000L, 4000L, 5000L};

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private AudioManager mAudioManager;
    private DisplayManager mDisplayManager;

    private int mLastRotation = -1;
    private int mLastVolumeTier = -1;
    private int mBootRetryIndex = 0;

    private boolean mReceiversRegistered = false;
    private boolean mAudioCallbackRegistered = false;

    public static void start(Context ctx) {
        try {
            ctx.startService(new Intent(ctx, DolbySyncService.class));
        } catch (Throwable ignored) {
        }
    }

    private static final class ApplyDolbyTask implements Runnable {
        private final DolbySyncService mOwner;

        ApplyDolbyTask(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void run() {
            mOwner.runApplyDolbyAndRetry();
        }
    }

    private static final class BootRetryTask implements Runnable {
        private final DolbySyncService mOwner;

        BootRetryTask(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void run() {
            mOwner.scheduleDolbySync();
        }
    }

    private static final class RouteDeviceCallback extends AudioDeviceCallback {
        private final DolbySyncService mOwner;
        private boolean mInitialCallbackSeen = false;

        RouteDeviceCallback(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            if (!mInitialCallbackSeen) {
                mInitialCallbackSeen = true;
                return;
            }
            mOwner.scheduleDolbySync();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            mOwner.scheduleDolbySync();
        }
    }

    private static final class RotationDisplayListener implements DisplayManager.DisplayListener {
        private final DolbySyncService mOwner;

        RotationDisplayListener(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                mOwner.syncRotationIfNeeded();
            }
        }
    }

    private static final class VolumeChangedReceiver extends BroadcastReceiver {
        private final DolbySyncService mOwner;

        VolumeChangedReceiver(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            if (ACTION_VOLUME_CHANGED.equals(intent.getAction())) {
                int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1);
                if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                    mOwner.syncVolumeTierIfNeeded();
                }
            }
        }
    }

    private final Runnable mApplyDolbyRunnable = new ApplyDolbyTask(this);
    private final Runnable mBootRetryRunnable = new BootRetryTask(this);
    private final AudioDeviceCallback mAudioDeviceCallback = new RouteDeviceCallback(this);
    private final DisplayManager.DisplayListener mDisplayListener = new RotationDisplayListener(this);
    private final BroadcastReceiver mVolumeReceiver = new VolumeChangedReceiver(this);

    @Override
    public void onCreate() {
        super.onCreate();
        mAudioManager = getSystemService(AudioManager.class);
        mDisplayManager = getSystemService(DisplayManager.class);

        DisplayColorController.applyAll(this);
        ScreenshotAccessibilityService.ensureEnabled(this);
        ensureScreenshotQsTileOnce();
        mLastRotation = DolbyController.getDisplayRotationDegrees(this);
        mLastVolumeTier = DolbyController.getVolumeTier(mAudioManager);
        scheduleDolbySync();

        if (mAudioManager != null && !mAudioCallbackRegistered) {
            mAudioManager.registerAudioDeviceCallback(mAudioDeviceCallback, mHandler);
            mAudioCallbackRegistered = true;
        }
        if (mDisplayManager != null) {
            mDisplayManager.registerDisplayListener(mDisplayListener, mHandler);
        }
        if (!mReceiversRegistered) {
            IntentFilter filter = new IntentFilter(ACTION_VOLUME_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mVolumeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mVolumeReceiver, filter);
            }
            mReceiversRegistered = true;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ScreenshotAccessibilityService.ensureEnabled(this);
        ensureScreenshotQsTileOnce();
        scheduleDolbySync();
        return START_STICKY;
    }

    private void ensureScreenshotQsTileOnce() {
        try {
            Context dps = createDeviceProtectedStorageContext();
            SharedPreferences sp = (dps != null ? dps : this)
                    .getSharedPreferences("schumann_qs_prefs", Context.MODE_PRIVATE);
            if (sp.getBoolean("qs_screenshot_tile_added", false)) {
                return;
            }
            String cur = Settings.Secure.getString(getContentResolver(), "sysui_qs_tiles");
            if (TextUtils.isEmpty(cur)) {
                return;
            }
            String spec = "custom(" + getPackageName() + "/.ScreenshotTileService)";
            if (!cur.contains("ScreenshotTileService")) {
                Settings.Secure.putString(getContentResolver(), "sysui_qs_tiles", cur + "," + spec);
            }
            sp.edit().putBoolean("qs_screenshot_tile_added", true).apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncRotationIfNeeded();
    }

    private void runApplyDolbyAndRetry() {
        DolbyController.applyAll(this);
        if (DolbyController.isLastEffectApplied()) {
            mBootRetryIndex = 0;
            mHandler.removeCallbacks(mBootRetryRunnable);
        } else if (mBootRetryIndex < BOOT_RETRY_DELAYS_MS.length) {
            long delay = BOOT_RETRY_DELAYS_MS[mBootRetryIndex++];
            mHandler.removeCallbacks(mBootRetryRunnable);
            mHandler.postDelayed(mBootRetryRunnable, delay);
        }
    }

    void scheduleDolbySync() {
        mHandler.removeCallbacks(mApplyDolbyRunnable);
        mHandler.postDelayed(mApplyDolbyRunnable, DOLBY_SYNC_DEBOUNCE_MS);
    }

    private void syncRotationIfNeeded() {
        int rot = DolbyController.getDisplayRotationDegrees(this);
        if (rot != mLastRotation) {
            mLastRotation = rot;
            scheduleDolbySync();
        }
    }

    private void syncVolumeTierIfNeeded() {
        int tier = DolbyController.getVolumeTier(mAudioManager);
        if (tier != mLastVolumeTier) {
            mLastVolumeTier = tier;
            scheduleDolbySync();
        }
    }

    @Override
    public void onDestroy() {
        mHandler.removeCallbacksAndMessages(null);
        if (mAudioManager != null && mAudioCallbackRegistered) {
            mAudioManager.unregisterAudioDeviceCallback(mAudioDeviceCallback);
            mAudioCallbackRegistered = false;
        }
        if (mDisplayManager != null) {
            mDisplayManager.unregisterDisplayListener(mDisplayListener);
        }
        if (mReceiversRegistered) {
            try {
                unregisterReceiver(mVolumeReceiver);
            } catch (Throwable ignored) {
            }
            mReceiversRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
