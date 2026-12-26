package com.hamza.kemet.throttle;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Public BroadcastReceiver invoked directly by Android ConnectivityService PendingIntent
 * the moment Mobile Data or Wi-Fi attaches after full sleep.
 */
public final class NetworkWakeReceiver extends BroadcastReceiver {
    public static final String ACTION_NET_CALLBACK_WAKE = "com.hamza.kemet.throttle.NET_CALLBACK_WAKE";

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final String action = intent != null ? intent.getAction() : "";
        final PendingResult pr = goAsync();

        EXEC.execute(() -> {
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mahbas:net_wake");
                    wl.setReferenceCounted(false);
                    wl.acquire(9000L);
                }

                RuleStore store = RuleStore.get(app);
                DiagLog.log(app, "WAKE_RX", "Fired action=" + action
                        + " sleeping=" + store.sleepingForNoNet
                        + " wanted=" + store.userWantedVpn
                        + " running=" + DataThrottleVpnService.isRunning
                        + " nets=" + NetworkStateHelper.describeNetworks(app));

                if (!store.autoWakeEnabled || !store.userWantedVpn || DataThrottleVpnService.isRunning) {
                    return;
                }

                // Cellular links can take 0.5-3s to report NET_CAPABILITY_INTERNET after initial callback
                for (int attempt = 1; attempt <= 4; attempt++) {
                    if (DataThrottleVpnService.isRunning) return;
                    if (NetworkStateHelper.hasRealInternet(app)) {
                        WakeArmer.attemptWakeFromBackground(app, "L1_NetWakeRx#" + attempt, attempt == 1);
                        return;
                    }
                    try { Thread.sleep(1100L); } catch (InterruptedException ignored) { break; }
                }

                // Still no validated real net; keep Layer 2 JobScheduler armed
                DiagLog.log(app, "WAKE_RX", "No real internet after 4 probes; keeping JobScheduler armed");
                WakeArmer.scheduleWakeJob(app, WakeArmer.JOB_ID_RETRY_WAKE, 4000L);
            } catch (Throwable t) {
                DiagLog.log(app, "WAKE_RX_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) {}
                try { if (pr != null) pr.finish(); } catch (Throwable ignored) {}
            }
        });
    }
}
