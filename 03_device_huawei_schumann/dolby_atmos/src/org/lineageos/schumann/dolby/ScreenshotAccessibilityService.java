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
import android.view.accessibility.AccessibilityEvent;

public final class ScreenshotAccessibilityService extends AccessibilityService {
    private static volatile ScreenshotAccessibilityService sInstance;
    private static volatile boolean sPending;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mShotTask = () -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);

    @Override
    protected void onServiceConnected() {
        sInstance = this;
        if (sPending) {
            sPending = false;
            runScreenshot();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        mHandler.removeCallbacks(mShotTask);
        super.onDestroy();
    }

    public static void ensureEnabled(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            String target = new ComponentName(ctx, ScreenshotAccessibilityService.class).flattenToString();
            String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(cur) || !cur.contains(ScreenshotAccessibilityService.class.getName())) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        TextUtils.isEmpty(cur) ? target : (cur + ":" + target));
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void requestScreenshot(Context ctx) {
        ensureEnabled(ctx);
        ScreenshotAccessibilityService s = sInstance;
        if (s != null) {
            sPending = false;
            s.runScreenshot();
        } else {
            sPending = true;
        }
    }

    private void runScreenshot() {
        mHandler.removeCallbacks(mShotTask);
        if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        }
        mHandler.postDelayed(mShotTask, 500L);
    }
}
