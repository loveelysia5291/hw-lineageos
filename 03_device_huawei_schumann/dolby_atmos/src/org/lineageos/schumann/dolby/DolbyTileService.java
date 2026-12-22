/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

public final class DolbyTileService extends TileService {
    private boolean mRegistered = false;

    private static final class StateChangedReceiver extends BroadcastReceiver {
        private final DolbyTileService mOwner;

        StateChangedReceiver(DolbyTileService owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            mOwner.refreshTile();
        }
    }

    private final BroadcastReceiver mReceiver = new StateChangedReceiver(this);

    @Override
    public void onStartListening() {
        super.onStartListening();
        try {
            startService(new Intent(this, DolbySyncService.class));
        } catch (Throwable ignored) {
        }
        if (!mRegistered) {
            IntentFilter filter = new IntentFilter(DolbyController.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mReceiver, filter);
            }
            mRegistered = true;
        }
        refreshTile();
    }

    @Override
    public void onStopListening() {
        if (mRegistered) {
            try {
                unregisterReceiver(mReceiver);
            } catch (Throwable ignored) {
            }
            mRegistered = false;
        }
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (!DolbyController.isHeadphoneConnected(this) && !DolbyController.isAdvancedMode(this)) {
            Toast.makeText(this, "擴音器模式時無法關閉", Toast.LENGTH_SHORT).show();
            DolbyController.applyAll(this);
            refreshTile();
            return;
        }
        boolean next = !DolbyController.isEnabled(this);
        DolbyController.setEnabled(this, next);
        refreshTile();
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        boolean enabled = DolbyController.isEnabled(this);
        int profile = DolbyController.getProfile(this);
        tile.setLabel("杜比全景聲");
        tile.setState(enabled ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) {
            String name = DolbyController.profileNameZh(profile);
            if (!enabled) {
                tile.setSubtitle("已關閉");
            } else if (DolbyController.isAdvancedMode(this)) {
                tile.setSubtitle(name + " · 進階");
            } else {
                tile.setSubtitle(name);
            }
        }
        tile.updateTile();
    }
}
