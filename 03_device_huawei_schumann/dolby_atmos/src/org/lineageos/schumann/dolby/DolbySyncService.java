/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;

import java.io.File;
import java.util.List;

public final class DolbySyncService extends Service {
    static final String ACTION_STREAM_DEVICES_CHANGED =
            "android.media.STREAM_DEVICES_CHANGED_ACTION";
    private static final String ACTION_APPLY = "org.lineageos.schumann.dolby.APPLY_CONFIG";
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
    private boolean mSyncReceiverRegistered = false;
    private boolean mAudioCallbackRegistered = false;
    private boolean mPlaybackCallbackRegistered = false;
    private ConfigFileObserver mConfigObserver;

    public static void start(Context ctx) {
        try {
            ctx.startService(new Intent(ctx, DolbySyncService.class));
        } catch (Throwable ignored) {
        }
    }

    public static void requestApply(Context ctx) {
        try {
            Intent i = new Intent(ctx, DolbySyncService.class);
            i.setAction(ACTION_APPLY);
            ctx.startService(i);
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
            String action = intent.getAction();
            if (ACTION_VOLUME_CHANGED.equals(action)) {
                int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1);
                if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                    mOwner.syncVolumeTierIfNeeded();
                }
            } else if (ACTION_STREAM_DEVICES_CHANGED.equals(action)) {
                int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1);
                if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                    mOwner.scheduleDolbySync();
                }
            } else if (AudioManager.ACTION_HEADSET_PLUG.equals(action)) {
                mOwner.scheduleDolbySync();
            }
        }
    }

    private static final class ConfigFileObserver extends FileObserver {
        private final DolbySyncService mOwner;

        ConfigFileObserver(DolbySyncService owner, File dir) {
            super(dir, MOVED_TO | CLOSE_WRITE);
            mOwner = owner;
        }

        @Override
        public void onEvent(int event, String path) {
            if (DolbyConfigStore.CONFIG_FILE_NAME.equals(path)) {
                mOwner.postScheduleDolbySync();
            }
        }
    }

    private static final class PlaybackHealthCallback extends AudioManager.AudioPlaybackCallback {
        private final DolbySyncService mOwner;

        PlaybackHealthCallback(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            if (!DolbyController.isEffectHealthy()) {
                mOwner.postScheduleDolbySync();
            }
        }
    }

    private static final class SyncRequestReceiver extends BroadcastReceiver {
        private final DolbySyncService mOwner;

        SyncRequestReceiver(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            mOwner.scheduleDolbySync();
        }
    }

    private final Runnable mApplyDolbyRunnable = new ApplyDolbyTask(this);
    private final Runnable mBootRetryRunnable = new BootRetryTask(this);
    private final AudioDeviceCallback mAudioDeviceCallback = new RouteDeviceCallback(this);
    private final AudioManager.AudioPlaybackCallback mPlaybackCallback =
            new PlaybackHealthCallback(this);
    private final DisplayManager.DisplayListener mDisplayListener = new RotationDisplayListener(this);
    private final BroadcastReceiver mVolumeReceiver = new VolumeChangedReceiver(this);
    private final BroadcastReceiver mSyncRequestReceiver = new SyncRequestReceiver(this);

    @Override
    public void onCreate() {
        super.onCreate();
        mAudioManager = getSystemService(AudioManager.class);
        mDisplayManager = getSystemService(DisplayManager.class);

        DolbyConfigStore.load(this);
        DisplayColorController.applyAll(this);
        mLastRotation = DolbyController.getDisplayRotationDegrees(this);
        mLastVolumeTier = DolbyController.getVolumeTier(mAudioManager);
        scheduleDolbySync();

        mConfigObserver = new ConfigFileObserver(this, DolbyConfigStore.configDir(this));
        mConfigObserver.startWatching();

        if (mAudioManager != null && !mAudioCallbackRegistered) {
            mAudioManager.registerAudioDeviceCallback(mAudioDeviceCallback, mHandler);
            mAudioCallbackRegistered = true;
        }
        if (mAudioManager != null && !mPlaybackCallbackRegistered) {
            mAudioManager.registerAudioPlaybackCallback(mPlaybackCallback, mHandler);
            mPlaybackCallbackRegistered = true;
        }
        if (mDisplayManager != null) {
            mDisplayManager.registerDisplayListener(mDisplayListener, mHandler);
        }
        if (!mReceiversRegistered) {
            IntentFilter filter = new IntentFilter(ACTION_VOLUME_CHANGED);
            filter.addAction(ACTION_STREAM_DEVICES_CHANGED);
            filter.addAction(AudioManager.ACTION_HEADSET_PLUG);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mVolumeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mVolumeReceiver, filter);
            }
            mReceiversRegistered = true;
        }
        if (!mSyncReceiverRegistered) {
            IntentFilter syncFilter = new IntentFilter(DolbyController.ACTION_SYNC_REQUEST);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mSyncRequestReceiver, syncFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mSyncRequestReceiver, syncFilter);
            }
            mSyncReceiverRegistered = true;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_APPLY.equals(intent.getAction())) {
            mHandler.removeCallbacks(mApplyDolbyRunnable);
            mHandler.post(mApplyDolbyRunnable);
        } else {
            scheduleDolbySync();
        }
        return START_STICKY;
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

    void postScheduleDolbySync() {
        mHandler.post(this::scheduleDolbySync);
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
        if (mConfigObserver != null) {
            mConfigObserver.stopWatching();
            mConfigObserver = null;
        }
        if (mAudioManager != null && mAudioCallbackRegistered) {
            mAudioManager.unregisterAudioDeviceCallback(mAudioDeviceCallback);
            mAudioCallbackRegistered = false;
        }
        if (mAudioManager != null && mPlaybackCallbackRegistered) {
            mAudioManager.unregisterAudioPlaybackCallback(mPlaybackCallback);
            mPlaybackCallbackRegistered = false;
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
        if (mSyncReceiverRegistered) {
            try {
                unregisterReceiver(mSyncRequestReceiver);
            } catch (Throwable ignored) {
            }
            mSyncReceiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
