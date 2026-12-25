package com.hamza.kemet.datacontrol;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;

/** Optional auto-start receiver when device reboots (only if user already granted VPN & enabled autoStart). */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        RuleStore store = RuleStore.get(context);
        if (!store.autoStartBoot) return;
        if (VpnService.prepare(context) != null) return; // VPN permission not yet granted
        Intent svc = new Intent(context, DataThrottleVpnService.class).setAction(DataThrottleVpnService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception ignored) {}
    }
}
