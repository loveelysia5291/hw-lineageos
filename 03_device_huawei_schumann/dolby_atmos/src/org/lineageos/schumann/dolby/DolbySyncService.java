/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Service;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;

public final class DolbySyncService extends Service {
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private AudioManager mAudioManager;
    private DisplayManager mDisplayManager;
    private int mLastRotation = -1;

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

    private final AudioDeviceCallback mAudioDeviceCallback = new RouteDeviceCallback(this);
    private final DisplayManager.DisplayListener mDisplayListener = new RotationDisplayListener(this);

    @Override
    public void onCreate() {
        super.onCreate();
        mAudioManager = getSystemService(AudioManager.class);
        mDisplayManager = getSystemService(DisplayManager.class);

        DisplayColorController.applyAll(this);
        DolbyController.applyAll(this);
        mLastRotation = DolbyController.getDisplayRotationDegrees(this);

        if (mAudioManager != null) {
            mAudioManager.registerAudioDeviceCallback(mAudioDeviceCallback, mHandler);
        }
        if (mDisplayManager != null) {
            mDisplayManager.registerDisplayListener(mDisplayListener, mHandler);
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

    @Override
    public void onDestroy() {
        if (mAudioManager != null) {
            mAudioManager.unregisterAudioDeviceCallback(mAudioDeviceCallback);
        }
        if (mDisplayManager != null) {
            mDisplayManager.unregisterDisplayListener(mDisplayListener);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
