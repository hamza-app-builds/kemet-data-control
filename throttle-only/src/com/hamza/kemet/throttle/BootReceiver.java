package com.hamza.kemet.throttle;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Restores VPN protection or re-arms auto-wake watchers after reboot or app upgrade.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String act = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(act)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(act)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(act)) {
            return;
        }
        try {
            RuleStore store = RuleStore.get(context);
            DiagLog.log(context, "BOOT", "Action=" + act + " autoStart=" + store.autoStartBoot
                    + " userWanted=" + store.userWantedVpn + " autoWake=" + store.autoWakeEnabled);
            if (!store.autoStartBoot && !store.userWantedVpn) return;

            if (store.autoStartBoot) {
                store.userWantedVpn = true;
            }
            if (NetworkStateHelper.hasRealInternet(context)) {
                store.sleepingForNoNet = false;
                store.saveSettingsSync();
                WakeArmer.attemptWakeFromBackground(context, "BootReceiver", true);
            } else if (store.autoWakeEnabled) {
                store.sleepingForNoNet = true;
                store.saveSettingsSync();
                WakeArmer.armSleepWatchers(context);
            }
        } catch (Throwable t) {
            DiagLog.log(context, "BOOT_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }
}
