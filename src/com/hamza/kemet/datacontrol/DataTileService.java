package com.hamza.kemet.datacontrol;

import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings Tile (#5) — appears right next to Wi-Fi & Bluetooth in the top notification shade!
 * Tap once to start or stop Kemet Data Control without opening the app.
 */
public final class DataTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileUi();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (DataThrottleVpnService.isRunning) {
            Intent stop = new Intent(this, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_STOP);
            try { startService(stop); } catch (Exception ignored) {}
        } else {
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                // Need first-time VPN consent -> open MainActivity cleanly
                Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (Build.VERSION.SDK_INT >= 34) {
                    try {
                        startActivityAndCollapse(android.app.PendingIntent.getActivity(
                                this, 99, open, android.app.PendingIntent.FLAG_IMMUTABLE));
                    } catch (Throwable ignored) {}
                } else {
                    try { startActivityAndCollapse(open); } catch (Throwable ignored) {}
                }
                return;
            }
            Intent start = new Intent(this, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_START);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start);
                else startService(start);
            } catch (Exception ignored) {}
        }
        updateTileUi();
    }

    private void updateTileUi() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean on = DataThrottleVpnService.isRunning;
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel("محبس الداتا");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (on) {
                long kbps = DataThrottleVpnService.deviceLiveBytesPerSec / 1024L;
                tile.setSubtitle(DataThrottleVpnService.isPausedOnWifi ? "واي فاي" : (kbps + " KB/s"));
            } else {
                tile.setSubtitle("متوقف");
            }
        }
        tile.updateTile();
    }
}
