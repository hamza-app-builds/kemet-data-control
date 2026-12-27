package com.hamza.kemet.throttle;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;

/** Private receiver for the explicit, immutable home-screen widget toggle PendingIntent. */
public final class WidgetToggleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null
                || !DataWidgetProvider.ACTION_WIDGET_TOGGLE.equals(intent.getAction())) return;

        if (DataThrottleVpnService.isRunning) {
            Intent stop = new Intent(context, DataThrottleVpnService.class)
                    .setAction(DataThrottleVpnService.ACTION_STOP);
            try { context.startService(stop); } catch (Throwable ignored) {}
        } else {
            Intent prep = VpnService.prepare(context);
            if (prep == null) {
                Intent start = new Intent(context, DataThrottleVpnService.class)
                        .setAction(DataThrottleVpnService.ACTION_START);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(start);
                    else context.startService(start);
                } catch (Throwable t) {
                    Intent trampoline = new Intent(context, WakeTrampolineActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { context.startActivity(trampoline); } catch (Throwable ignored) {}
                }
            } else {
                Intent main = new Intent(context, MainActivity.class)
                        .putExtra("request_vpn_now", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { context.startActivity(main); } catch (Throwable ignored) {}
            }
        }
        DataWidgetProvider.updateAllWidgets(context);
    }
}
