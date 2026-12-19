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
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;

public final class DolbySyncService extends Service {
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private AudioManager mAudioManager;
    private DisplayManager mDisplayManager;
    private int mLastRotation = -1;
    private int mLastVolumeTier = -1;
    private boolean mVolumeReceiverRegistered = false;
    private boolean mScreenReceiverRegistered = false;

    private static final class RouteDeviceCallback extends AudioDeviceCallback {
        private final DolbySyncService mOwner;

        RouteDeviceCallback(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            DolbyController.applyAll(mOwner);
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            DolbyController.applyAll(mOwner);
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
            int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1);
            if (stream == AudioManager.STREAM_MUSIC || stream == -1) {
                mOwner.syncVolumeTierIfNeeded();
            }
        }
    }

    private static final class ScreenOnReceiver extends BroadcastReceiver {
        private final DolbySyncService mOwner;

        ScreenOnReceiver(DolbySyncService owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                DisplayColorController.applyAll(mOwner);
                mOwner.mHandler.postDelayed(() -> DisplayColorController.applyAll(mOwner), 250L);
            }
        }
    }

    private final AudioDeviceCallback mAudioDeviceCallback = new RouteDeviceCallback(this);
    private final DisplayManager.DisplayListener mDisplayListener = new RotationDisplayListener(this);
    private final BroadcastReceiver mVolumeReceiver = new VolumeChangedReceiver(this);
    private final BroadcastReceiver mScreenReceiver = new ScreenOnReceiver(this);

    @Override
    public void onCreate() {
        super.onCreate();
        mAudioManager = getSystemService(AudioManager.class);
        mDisplayManager = getSystemService(DisplayManager.class);

        DisplayColorController.applyAll(this);
        DolbyController.applyAll(this);
        mLastRotation = DolbyController.getDisplayRotationDegrees(this);
        mLastVolumeTier = DolbyController.getVolumeTier(mAudioManager);

        if (mAudioManager != null) {
            mAudioManager.registerAudioDeviceCallback(mAudioDeviceCallback, mHandler);
        }
        if (mDisplayManager != null) {
            mDisplayManager.registerDisplayListener(mDisplayListener, mHandler);
        }
        if (!mVolumeReceiverRegistered) {
            IntentFilter vf = new IntentFilter(ACTION_VOLUME_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mVolumeReceiver, vf, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mVolumeReceiver, vf);
            }
            mVolumeReceiverRegistered = true;
        }
        if (!mScreenReceiverRegistered) {
            IntentFilter sf = new IntentFilter();
            sf.addAction(Intent.ACTION_SCREEN_ON);
            sf.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mScreenReceiver, sf, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mScreenReceiver, sf);
            }
            mScreenReceiverRegistered = true;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        DisplayColorController.applyAll(this);
        DolbyController.applyAll(this);
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncRotationIfNeeded();
    }

    private void syncRotationIfNeeded() {
        int rot = DolbyController.getDisplayRotationDegrees(this);
        if (rot != mLastRotation) {
            mLastRotation = rot;
            DolbyController.applyAll(this);
        }
    }

    private void syncVolumeTierIfNeeded() {
        int tier = DolbyController.getVolumeTier(mAudioManager);
        if (tier != mLastVolumeTier) {
            mLastVolumeTier = tier;
            DolbyController.applyAll(this);
        }
    }

    @Override
    public void onDestroy() {
        if (mAudioManager != null) {
            mAudioManager.unregisterAudioDeviceCallback(mAudioDeviceCallback);
        }
        if (mDisplayManager != null) {
            mDisplayManager.unregisterDisplayListener(mDisplayListener);
        }
        if (mVolumeReceiverRegistered) {
            try {
                unregisterReceiver(mVolumeReceiver);
            } catch (Throwable ignored) {
            }
            mVolumeReceiverRegistered = false;
        }
        if (mScreenReceiverRegistered) {
            try {
                unregisterReceiver(mScreenReceiver);
            } catch (Throwable ignored) {
            }
            mScreenReceiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
