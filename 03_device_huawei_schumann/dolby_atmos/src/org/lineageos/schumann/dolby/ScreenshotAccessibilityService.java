/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * Minimal privileged AccessibilityService used solely to collapse the QS shade
 * and trigger system screenshot via GLOBAL_ACTION_TAKE_SCREENSHOT without user
 * MediaProjection prompts or manual permission dialogs.
 */
public final class ScreenshotAccessibilityService extends AccessibilityService {
    private static final String TAG = "SchumannScreenshot";
    private static final long SHADE_COLLAPSE_DELAY_MS = 450L;
    private static final long PENDING_TIMEOUT_MS = 3000L;

    private static volatile ScreenshotAccessibilityService sInstance;
    private static volatile boolean sPendingScreenshot = false;
    private static volatile long sPendingDeadlineMs = 0L;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mTakeScreenshotRunnable = new Runnable() {
        @Override
        public void run() {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        if (sPendingScreenshot) {
            boolean valid = System.currentTimeMillis() <= sPendingDeadlineMs;
            sPendingScreenshot = false;
            if (valid) {
                triggerCollapseAndScreenshot();
            }
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // No accessibility events subscribed or read.
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        mHandler.removeCallbacks(mTakeScreenshotRunnable);
        super.onDestroy();
    }

    public static boolean isConnected() {
        return sInstance != null;
    }

    public static boolean ensureEnabled(Context context) {
        try {
            ContentResolver cr = context.getContentResolver();
            ComponentName target = new ComponentName(context, ScreenshotAccessibilityService.class);
            String fullName = target.flattenToString();
            String shortName = target.flattenToShortString();
            String existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);

            boolean alreadyPresent = false;
            if (!TextUtils.isEmpty(existing)) {
                String[] parts = existing.split(":");
                for (String part : parts) {
                    if (TextUtils.isEmpty(part)) {
                        continue;
                    }
                    ComponentName parsed = ComponentName.unflattenFromString(part);
                    if (target.equals(parsed) || fullName.equals(part) || shortName.equals(part)) {
                        alreadyPresent = true;
                        break;
                    }
                }
            }

            if (!alreadyPresent) {
                String updated = TextUtils.isEmpty(existing) ? fullName : (existing + ":" + fullName);
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ensureEnabled failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean requestScreenshot(Context context) {
        boolean enabled = ensureEnabled(context);
        ScreenshotAccessibilityService instance = sInstance;
        if (instance != null) {
            sPendingScreenshot = false;
            instance.triggerCollapseAndScreenshot();
            return true;
        }
        if (enabled) {
            sPendingDeadlineMs = System.currentTimeMillis() + PENDING_TIMEOUT_MS;
            sPendingScreenshot = true;
            return true;
        }
        return false;
    }

    private void triggerCollapseAndScreenshot() {
        mHandler.removeCallbacks(mTakeScreenshotRunnable);
        if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        }
        mHandler.postDelayed(mTakeScreenshotRunnable, SHADE_COLLAPSE_DELAY_MS);
    }
}
