/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Application;

public final class DolbyApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        if (DolbyController.isServiceProcess(this)) {
            DisplayColorController.applyAll(this);
            DolbySyncService.start(this);
        }
    }
}
