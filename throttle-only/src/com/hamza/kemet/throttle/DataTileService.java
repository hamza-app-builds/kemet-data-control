package com.hamza.kemet.throttle;

import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import java.util.Locale;

/**
 * Quick Settings Tile — toggles محبس الداتا in 1 tap AND acts as an extra opportunistic
 * wake check whenever the user pulls down the Quick Settings shade to turn on Wi-Fi/Data.
 */
public final class DataTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        try {
            RuleStore store = RuleStore.get(this);
            if (store.autoWakeEnabled && store.sleepingForNoNet && store.userWantedVpn
                    && !DataThrottleVpnService.isRunning && NetworkStateHelper.hasRealInternet(this)) {
                WakeArmer.attemptWakeFromBackground(this, "L3_QuickTile", false);
            }
        } catch (Throwable ignored) {}
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (DataThrottleVpnService.isRunning) {
            Intent stop = new Intent(this, DataThrottleVpnService.class)
                    .setAction(DataThrottleVpnService.ACTION_STOP);
            try { startService(stop); } catch (Throwable ignored) {}
        } else {
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                Intent open = new Intent(this, MainActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                open.putExtra("request_vpn_now", true);
                startActivityAndCollapse(open);
            } else {
                Intent start = new Intent(this, DataThrottleVpnService.class)
                        .setAction(DataThrottleVpnService.ACTION_START);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start);
                    else startService(start);
                } catch (Throwable ignored) {}
            }
        }
        refreshTile();
    }

    private void refreshTile() {
        Tile t = getQsTile();
        if (t == null) return;
        RuleStore store = RuleStore.get(this);
        if (DataThrottleVpnService.isRunning) {
            t.setState(Tile.STATE_ACTIVE);
            long kb = store.getTotalLiveKBps();
            t.setLabel(store.pausedByUser ? "محبس الداتا (مؤقت)"
                    : String.format(Locale.US, "محبس %dK", kb));
        } else if (store.sleepingForNoNet && store.userWantedVpn) {
            t.setState(Tile.STATE_INACTIVE);
            t.setLabel("محبس (نائم)");
        } else {
            t.setState(Tile.STATE_INACTIVE);
            t.setLabel("محبس الداتا");
        }
        t.updateTile();
    }
}
