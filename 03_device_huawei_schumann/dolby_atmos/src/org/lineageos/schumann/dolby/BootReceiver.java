/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        DisplayColorController.applyAll(context);
        DolbySyncService.start(context);
    }
}
