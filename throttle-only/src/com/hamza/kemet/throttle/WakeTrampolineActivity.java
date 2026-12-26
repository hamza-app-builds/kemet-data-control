package com.hamza.kemet.throttle;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;

/**
 * Invisible foreground trampoline launched when the user taps the fallback wake notification.
 * Starts DataThrottleVpnService with guaranteed foreground exemption and finishes immediately.
 */
public final class WakeTrampolineActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            WakeArmer.cancelFallbackWakeNotification(this);
            Intent prep = VpnService.prepare(this);
            if (prep == null) {
                RuleStore store = RuleStore.get(this);
                store.userWantedVpn = true;
                store.sleepingForNoNet = false;
                store.saveSettingsSync();
                Intent svc = new Intent(this, DataThrottleVpnService.class)
                        .setAction(DataThrottleVpnService.ACTION_WAKE_START);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                DiagLog.log(this, "WAKE_TAP", "Started VPN via WakeTrampolineActivity");
            } else {
                Intent main = new Intent(this, MainActivity.class);
                main.putExtra("request_vpn_now", true);
                main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(main);
            }
        } catch (Throwable t) {
            DiagLog.log(this, "WAKE_TAP_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        finish();
    }
}
