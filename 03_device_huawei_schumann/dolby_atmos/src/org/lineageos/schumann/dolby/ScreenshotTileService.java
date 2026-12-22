/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public final class ScreenshotTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        ScreenshotAccessibilityService.ensureEnabled(this);
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setLabel(getString(R.string.screenshot_title));
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_screenshot_tile));
            tile.setState(Tile.STATE_INACTIVE);
            tile.updateTile();
        }
    }

    @Override
    public void onClick() {
        super.onClick();
        ScreenshotAccessibilityService.requestScreenshot(this);
    }
}
