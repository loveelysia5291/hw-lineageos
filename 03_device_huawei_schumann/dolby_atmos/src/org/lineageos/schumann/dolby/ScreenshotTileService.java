/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

public final class ScreenshotTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        ScreenshotAccessibilityService.ensureEnabled(this);
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (!ScreenshotAccessibilityService.requestScreenshot(this)) {
            Toast.makeText(this, getString(R.string.screenshot_tile_title), Toast.LENGTH_SHORT).show();
        }
        refreshTile();
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setLabel(getString(R.string.screenshot_tile_title));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_screenshot_tile));
        tile.setState(Tile.STATE_INACTIVE);
        tile.updateTile();
    }
}
